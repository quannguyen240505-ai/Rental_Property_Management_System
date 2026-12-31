"""Synthetic only. No MySQL, network, real identity, or write operations."""
import copy
import contextlib
import io
import tempfile
import json
import unittest
from pathlib import Path
from unittest.mock import patch
from uuid import UUID

import manifest as m


def uid(n):
    return str(UUID(int=n))


P, ROOM, C, O, T, H, A, R = (uid(i) for i in range(1, 9))
FROM = "2026-01-02T00:00:00Z"
OCC = "2026-01-02T01:00:00.123456Z"
HAND = "2026-01-02T03:00:00.123456Z"
REL = "2026-01-02T05:00:00.123456Z"
CUT = "2026-01-03T00:00:00Z"
EX = "2026-01-03T00:01:00Z"
DIR = "F:/Rental_Workspace/Infrastructure/MySQL_QA_3308/data/"
SCHEMA = "rental_property_test_db"


def fixture():
    common = dict(schemaVersion=1, qaRunId="qa-synthetic", candidateSha="a" * 40,
                  propertyId=P, coverageFrom=FROM, cutoverAt=CUT, extractedAt=EX, observationOnly=True)
    row = dict(propertyId=P, roomId=ROOM, contractId=C, occupancyId=O, tenantUserId=T, holdId=H,
               occupiedAt=OCC, releasedAt=REL)
    identity = {k: row[k] for k in m.ID_FIELDS}
    occ = dict(identity, operationId=A, operationType="OCCUPY", roomStatus="OCCUPIED", appliedAt=OCC)
    release = dict(identity, operationId=R, operationType="RELEASE", tenantUserId=None,
                   holdId=None, roomStatus="AVAILABLE", appliedAt=REL)
    prop = dict(common, service="Property", propertyExists=True,
                qaTarget=dict(port=3308, schema=SCHEMA, datadir=DIR),
                occupancies=[row], operations=[occ, release],
                currentRooms=[dict(propertyId=P, roomId=ROOM, status="AVAILABLE")], coverageRows=[])
    rental = dict(common, service="Rental", candidateSha="b" * 40, blockingFindings=[],
                  occupancies=[dict(row, contractStatus="ENDED", activationStatus="ACKNOWLEDGED",
                                    occupyOperationId=A, releaseOperationId=R, releaseStatus="ACKNOWLEDGED",
                                    hasCheckout=True, handedOverAt=HAND)])
    return prop, rental


def output_rows(p):
    meta = dict(kind="meta", port=3308, schema=SCHEMA, datadir=DIR, guard=1, extractedAt=EX)
    data = [meta, dict(kind="property", propertyId=P)]
    for k, field in [("room", "currentRooms"), ("occupancy", "occupancies"),
                     ("operation", "operations"), ("coverage", "coverageRows")]:
        data.extend(dict(kind=k, **r) for r in p[field])
    data.append(dict(kind="end"))
    return "\n".join(json.dumps(x) for x in data).encode()


def parse(raw):
    return m.parse_export(raw, property_id=P, schema=SCHEMA, datadir=DIR, run_id="qa-synthetic",
                          candidate_sha="a" * 40, coverage_from=FROM, cutover_at=CUT)


class ExportContract(unittest.TestCase):
    def test_query_is_read_only_and_guarded(self):
        q = m.build_query(P, SCHEMA, DIR)
        statements = [x.strip() for x in q.split(";") if x.strip()]
        self.assertEqual(len(statements), 10)
        self.assertTrue(statements[0].startswith("SET SESSION TRANSACTION"))
        self.assertEqual(statements[1], "START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY")
        self.assertEqual(statements[-2], "COMMIT")
        for sql in statements[2:-2]:
            self.assertTrue(sql.startswith("SELECT "))
            self.assertIn("@@port=3308", sql)
            self.assertIn("DATABASE()='rental_property_test_db'", sql)
            self.assertIn("@@datadir", sql)
        self.assertNotRegex(q.upper(), r"\b(INSERT|UPDATE|DELETE|ALTER|DROP|CREATE|TRUNCATE|GRANT)\b")
        self.assertIn("LIMIT 20001", q)

    def test_dangerous_target_or_injected_identifiers_rejected(self):
        for schema, directory, property_id in [
            ("rental_property_db", DIR, P), ("rental_property_test_db'; DROP TABLE x", DIR, P),
            (SCHEMA, "C:/ProgramData/MySQL/Data", P), (SCHEMA, "F:/different/data", P),
            (SCHEMA, DIR, "abc' OR 1=1"),
        ]:
            with self.subTest(schema=schema), self.assertRaises(m.Invalid):
                m.build_query(property_id, schema, directory)

    def test_parse_export_observation(self):
        p, _ = fixture()
        out = parse(output_rows(p))
        self.assertTrue(out["observationOnly"])
        self.assertEqual(out["operations"], p["operations"])
        self.assertEqual(out["occupancies"], p["occupancies"])

    def test_target_guard_rejected(self):
        p, _ = fixture()
        data = output_rows(p).replace(b'"guard": 1', b'"guard": 0')
        with self.assertRaises(m.Invalid):
            parse(data)

    def test_wrong_port_rejected(self):
        p, _ = fixture()
        with self.assertRaises(m.Invalid):
            parse(output_rows(p).replace(b'"port": 3308', b'"port": 3306'))

    def test_missing_end_rejected(self):
        p, _ = fixture()
        with self.assertRaises(m.Invalid):
            parse(b"\n".join(output_rows(p).splitlines()[:-1]))

    def test_missing_property_rejected(self):
        p, _ = fixture()
        data = output_rows(p).splitlines()
        del data[1]
        with self.assertRaises(m.Invalid):
            parse(b"\n".join(data))

    def test_duplicate_json_key_rejected(self):
        with self.assertRaises(m.Invalid):
            m.decode(b'{"kind":"one","kind":"two"}')

    def test_truncated_row_limit_rejected(self):
        p, _ = fixture()
        old = m.MAX_ROWS
        try:
            m.MAX_ROWS = 1
            with self.assertRaisesRegex(m.Invalid, "ROW_LIMIT"):
                parse(output_rows(p))
        finally:
            m.MAX_ROWS = old

    def test_time_precision_not_rounded(self):
        with self.assertRaises(m.Invalid):
            m.instant("2026-01-02T01:00:00.1234567Z")
        with self.assertRaises(m.Invalid):
            m.instant("2026-01-02T01:00:00+00:00")
        self.assertEqual(m.instant(OCC).microsecond, 123456)

    def test_canonical_uuid_rejects_short_or_uppercase(self):
        for value in ("1-1-1-1-1", "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA"):
            with self.assertRaises(m.Invalid):
                m.uuid(value)


class OfflineChecker(unittest.TestCase):
    def assert_finding(self, p, r, code):
        result = m.check(p, r)
        self.assertEqual(result["comparison"], "MISMATCH")
        self.assertIn(code, result["findings"])
        self.assertEqual(result["attestation"], "NOT_AUTHORIZED")

    def test_matching_never_authorizes(self):
        p, r = fixture()
        x = m.check(p, r)
        self.assertEqual(x["comparison"], "MATCHED_OBSERVATIONS")
        self.assertEqual(x["attestation"], "NOT_AUTHORIZED")
        self.assertEqual(len(x["mandatoryUnverified"]), 4)
        self.assertEqual(x["findings"], {})

    def test_empty_is_observation_not_verified(self):
        p, r = fixture()
        p["occupancies"], p["operations"], r["occupancies"] = [], [], []
        result = m.check(p, r)
        self.assertEqual(result["comparison"], "MATCHED_OBSERVATIONS")
        self.assertEqual(result["attestation"], "NOT_AUTHORIZED")

    def test_missing_each_direction(self):
        p, r = fixture()
        r["occupancies"] = []
        self.assert_finding(p, r, "MISSING_RENTAL_OCCUPANCY")
        p, r = fixture()
        p["occupancies"], p["operations"] = [], []
        self.assert_finding(p, r, "MISSING_PROPERTY_OCCUPANCY")

    def test_identity_mismatch(self):
        p, r = fixture()
        r["occupancies"][0]["tenantUserId"] = uid(10)
        self.assert_finding(p, r, "CROSS_SERVICE_IDENTITY_OR_TIME_MISMATCH")

    def test_microsecond_mismatch(self):
        p, r = fixture()
        r["occupancies"][0]["occupiedAt"] = "2026-01-02T01:00:00.123457Z"
        self.assert_finding(p, r, "CROSS_SERVICE_IDENTITY_OR_TIME_MISMATCH")

    def test_missing_release_ack(self):
        p, r = fixture()
        p["operations"].pop()
        self.assert_finding(p, r, "ACK_CARDINALITY")

    def test_ack_identity_mismatch(self):
        p, r = fixture()
        p["operations"][0]["tenantUserId"] = uid(10)
        self.assert_finding(p, r, "OCCUPY_ACK_MISMATCH")

    def test_ack_timestamp_mismatch(self):
        p, r = fixture()
        p["operations"][1]["appliedAt"] = "2026-01-02T05:00:00.123457Z"
        self.assert_finding(p, r, "RELEASE_ACK_MISMATCH")

    def test_operation_id_mismatch(self):
        p, r = fixture()
        r["occupancies"][0]["occupyOperationId"] = uid(99)
        self.assert_finding(p, r, "RENTAL_OCCUPY_OPERATION_MISMATCH")

    def test_release_operation_id_mismatch(self):
        p, r = fixture()
        r["occupancies"][0]["releaseOperationId"] = uid(99)
        self.assert_finding(p, r, "RENTAL_RELEASE_OPERATION_MISMATCH")

    def test_orphan_operation(self):
        p, r = fixture()
        p["operations"].append(dict(p["operations"][0], operationId=uid(10), occupancyId=uid(11)))
        self.assert_finding(p, r, "ORPHAN_OPERATION_IN_SCOPE")

    def test_release_at_coverage_boundary_still_checks_ack(self):
        p, r = fixture()
        p["coverageFrom"] = r["coverageFrom"] = REL
        p["operations"].pop()
        self.assert_finding(p, r, "ACK_CARDINALITY")

    def test_prior_closed_history_not_required_on_other_side(self):
        p, r = fixture()
        p["coverageFrom"] = r["coverageFrom"] = "2026-01-02T06:00:00Z"
        r["occupancies"] = []
        self.assertEqual(m.check(p, r)["comparison"], "MATCHED_OBSERVATIONS")

    # Property-side contract fixtures only, not the final raw Rental adapter.
    # These exercise offline reconciliation, not the runtime recipient endpoint.
    def test_release_exactly_at_coverage_start_retains_both_acks(self):
        p, r = fixture()
        p["coverageFrom"] = r["coverageFrom"] = REL
        result = m.check(p, r)
        self.assertEqual(result["comparison"], "MATCHED_OBSERVATIONS")
        self.assertEqual(result["counts"]["propertyInScope"], 1)
        self.assertEqual(result["counts"]["rentalInScope"], 1)
        self.assertEqual(result["attestation"], "NOT_AUTHORIZED")

    def test_release_one_microsecond_before_coverage_start_is_outside_comparison(self):
        p, r = fixture()
        p["coverageFrom"] = r["coverageFrom"] = "2026-01-02T05:00:00.123457Z"
        r["occupancies"] = []
        result = m.check(p, r)
        self.assertEqual(result["comparison"], "MATCHED_OBSERVATIONS")
        self.assertEqual(result["counts"]["propertyOccupancies"], 1)
        self.assertEqual(result["counts"]["propertyInScope"], 0)
        self.assertIn("historical_membership_completeness", result["mandatoryUnverified"])
        self.assertEqual(result["attestation"], "NOT_AUTHORIZED")

    def test_occupancy_started_before_coverage_and_continues_into_it(self):
        p, r = fixture()
        p["coverageFrom"] = r["coverageFrom"] = HAND
        result = m.check(p, r)
        self.assertEqual(result["counts"]["propertyInScope"], 1)
        self.assertEqual(result["comparison"], "MATCHED_OBSERVATIONS")
        r["occupancies"] = []
        self.assert_finding(p, r, "MISSING_RENTAL_OCCUPANCY")

    def test_orphan_ack_exactly_at_coverage_start_blocks(self):
        p, r = fixture()
        p["coverageFrom"] = r["coverageFrom"] = REL
        p["operations"].append(dict(p["operations"][1], operationId=uid(20),
                                    occupancyId=uid(21)))
        self.assert_finding(p, r, "ORPHAN_OPERATION_IN_SCOPE")

    def test_adjacent_new_tenant_preserves_historical_identity(self):
        p, r = fixture()
        # A second occupancy opens at the exact release instant of the first.
        # Current room membership must not replace the first tenant evidence.
        row = dict(p["occupancies"][0], occupancyId=uid(20), contractId=uid(21),
                   tenantUserId=uid(22), holdId=uid(23), occupiedAt=REL, releasedAt=None)
        p["occupancies"].append(row)
        p["operations"].append(dict({k: row[k] for k in m.ID_FIELDS},
                                    operationId=uid(24), operationType="OCCUPY",
                                    roomStatus="OCCUPIED", appliedAt=REL))
        p["currentRooms"][0]["status"] = "OCCUPIED"
        r["occupancies"].append(dict(row, contractStatus="ACTIVE", activationStatus="ACKNOWLEDGED",
                                    occupyOperationId=uid(24), releaseOperationId=None,
                                    releaseStatus=None, hasCheckout=False, handedOverAt=None))
        result = m.check(p, r)
        self.assertEqual(result["comparison"], "MATCHED_OBSERVATIONS")
        self.assertEqual(result["counts"]["propertyInScope"], 2)
        r["occupancies"][0]["tenantUserId"] = uid(22)
        self.assert_finding(p, r, "CROSS_SERVICE_IDENTITY_OR_TIME_MISMATCH")

    def test_distinct_handover_and_release_preserved(self):
        p, r = fixture()
        self.assertLess(m.instant(HAND), m.instant(REL))
        self.assertEqual(m.check(p, r)["comparison"], "MATCHED_OBSERVATIONS")
        # Substituting handover for the durable release timestamp cannot match.
        r["occupancies"][0]["releasedAt"] = HAND
        self.assert_finding(p, r, "CROSS_SERVICE_IDENTITY_OR_TIME_MISMATCH")

    def test_empty_with_legacy_blocker_cannot_match(self):
        p, r = fixture()
        p["occupancies"], p["operations"], r["occupancies"] = [], [], []
        r["blockingFindings"] = ["UNRESOLVED_LEGACY_MEMBERSHIP"]
        self.assert_finding(p, r, "RENTAL_REPORTED_BLOCKERS")

    def test_awaiting_release_is_not_a_durable_ack(self):
        p, r = fixture()
        r["occupancies"][0]["releaseStatus"] = "AWAITING"
        self.assert_finding(p, r, "UNSETTLED_RELEASE")

    def test_two_distinct_ack_operations_for_same_occupancy_block(self):
        p, r = fixture()
        p["operations"].append(dict(p["operations"][0], operationId=uid(20)))
        self.assert_finding(p, r, "ACK_CARDINALITY")

    def test_missing_legacy_handover(self):
        p, r = fixture()
        r["occupancies"][0]["handedOverAt"] = None
        self.assert_finding(p, r, "MISSING_OR_INCONSISTENT_HANDOVER")

    def test_late_handover_rejected(self):
        p, r = fixture()
        r["occupancies"][0]["handedOverAt"] = "2026-01-02T06:00:00Z"
        self.assert_finding(p, r, "INVALID_HANDOVER_INTERVAL")

    def test_pending_activation_blocks_even_if_runtime_can_retry(self):
        p, r = fixture()
        r["occupancies"][0]["activationStatus"] = "PENDING"
        self.assert_finding(p, r, "UNSETTLED_ACTIVATION")

    def test_pending_release_blocks(self):
        p, r = fixture()
        r["occupancies"][0]["releaseStatus"] = "PENDING"
        self.assert_finding(p, r, "UNSETTLED_RELEASE")

    def test_post_cutover_write_blocks(self):
        p, r = fixture()
        p["operations"][1]["appliedAt"] = "2026-01-03T00:00:00.000001Z"
        self.assert_finding(p, r, "POST_CUTOVER_OPERATION")

    def test_post_cutover_occupancy_blocks(self):
        p, r = fixture()
        p["occupancies"][0]["releasedAt"] = "2026-01-03T00:00:00.000001Z"
        self.assert_finding(p, r, "POST_CUTOVER_OCCUPANCY_WRITE")

    def test_invalid_interval_blocks(self):
        p, r = fixture()
        p["occupancies"][0]["releasedAt"] = FROM
        self.assert_finding(p, r, "INVALID_INTERVAL")

    def test_overlapping_rooms(self):
        p, r = fixture()
        p["occupancies"].append(dict(p["occupancies"][0], occupancyId=uid(10), contractId=uid(11),
                                     holdId=None, tenantUserId=uid(12)))
        self.assert_finding(p, r, "OVERLAPPING_OCCUPANCY")

    def test_duplicate_occupancy(self):
        p, r = fixture()
        p["occupancies"].append(copy.deepcopy(p["occupancies"][0]))
        self.assert_finding(p, r, "DUPLICATE_OCCUPANCY")

    def test_current_occupied_without_ledger(self):
        p, r = fixture()
        p["currentRooms"][0]["status"] = "OCCUPIED"
        self.assert_finding(p, r, "CURRENT_OCCUPIED_WITHOUT_LEDGER")

    def test_open_ledger_current_mismatch(self):
        p, r = fixture()
        p["occupancies"][0]["releasedAt"] = None
        self.assert_finding(p, r, "OPEN_LEDGER_CURRENT_ROOM_MISMATCH")

    def test_matching_open_occupancy(self):
        p, r = fixture()
        p["occupancies"][0]["releasedAt"] = None
        p["operations"].pop()
        p["currentRooms"][0]["status"] = "OCCUPIED"
        r["occupancies"][0].update(releasedAt=None, releaseStatus=None, releaseOperationId=None,
                                  contractStatus="ACTIVE", hasCheckout=False, handedOverAt=None)
        self.assertEqual(m.check(p, r)["comparison"], "MATCHED_OBSERVATIONS")

    def test_removed_historical_room_not_inferred_from_current_membership(self):
        p, r = fixture()
        p["currentRooms"] = []
        result = m.check(p, r)
        self.assertEqual(result["comparison"], "MATCHED_OBSERVATIONS")
        self.assertIn("historical_membership_completeness", result["mandatoryUnverified"])

    def test_existing_coverage_blocks_first_provisioning(self):
        p, r = fixture()
        p["coverageRows"] = [{"state": "REVOKED"}]
        self.assert_finding(p, r, "EXISTING_COVERAGE_REQUIRES_SEPARATE_WORKFLOW")

    def test_reported_external_blocker(self):
        p, r = fixture()
        r["blockingFindings"] = ["LEGACY_GAP"]
        self.assert_finding(p, r, "RENTAL_REPORTED_BLOCKERS")

    def test_scope_mismatch_rejected(self):
        p, r = fixture()
        r["qaRunId"] = "other-run"
        with self.assertRaisesRegex(m.Invalid, "MANIFEST_SCOPE_MISMATCH"):
            m.check(p, r)

    def test_invalid_target_rejected_offline(self):
        p, r = fixture()
        p["qaTarget"]["port"] = 3306
        with self.assertRaises(m.Invalid):
            m.check(p, r)

    def test_missing_rental_fields_rejected(self):
        p, r = fixture()
        del r["occupancies"][0]["handedOverAt"]
        with self.assertRaisesRegex(m.Invalid, "OCCUPANCY_FIELDS"):
            m.check(p, r)


class EntryPoint(unittest.TestCase):
    def test_export_without_approval_never_launches_mysql(self):
        args = ["export-property", "--mysql", "unused", "--user", "unused", "--schema", SCHEMA,
                "--expected-datadir", DIR, "--property-id", P, "--run-id", "test",
                "--candidate-sha", "a" * 40, "--coverage-from", FROM, "--cutover-at", CUT, "--out", "unused"]
        with patch.object(m.subprocess, "run") as run, contextlib.redirect_stderr(io.StringIO()) as err:
            self.assertEqual(m.main(args), 2)
            run.assert_not_called()
            self.assertIn("QA_APPROVAL_REQUIRED", err.getvalue())

    def run_check(self, p, r):
        with tempfile.TemporaryDirectory() as directory:
            pp, rp = Path(directory) / "property.json", Path(directory) / "rental.json"
            pp.write_text(json.dumps(p), encoding="utf-8")
            rp.write_text(json.dumps(r), encoding="utf-8")
            with patch.object(m.subprocess, "run") as run, contextlib.redirect_stdout(io.StringIO()) as out:
                status = m.main(["check", "--diagnostic", "--property", str(pp), "--rental", str(rp)])
                run.assert_not_called()
            return status, json.loads(out.getvalue())

    def test_check_cli_matching_offline(self):
        status, result = self.run_check(*fixture())
        self.assertEqual(status, 0)
        self.assertEqual(result["comparison"], "DIAGNOSTIC_MATCHED_OBSERVATIONS")
        self.assertEqual(result["attestation"], "NOT_AUTHORIZED")
        self.assertEqual(len(result["inputSha256"]["property"]), 64)

    def test_check_cli_mismatch_offline(self):
        p, r = fixture()
        r["occupancies"] = []
        status, result = self.run_check(p, r)
        self.assertEqual(status, 2)
        self.assertIn("MISSING_RENTAL_OCCUPANCY", result["findings"])
        self.assertNotIn(T, json.dumps(result))


# Synthetic review adapter. No trusted runtime anchor is created here. Tests
# exercise the checker against independent immutable archive bytes supplied by
# the caller, and deliberately synthetic review anchors.
def review_fixture(archive_bytes, case_number, *, action="CHECK", phase="single", suffix="", after_coverage=None, after_times=None, negative=True, drift=False):
    import io, zipfile
    from collections import Counter
    with zipfile.ZipFile(io.BytesIO(archive_bytes)) as z:
        base=next(n.rsplit('/',1)[0] for n in z.namelist() if n.startswith(f"fixtures/{case_number:02d}-") and n.endswith("/synthetic-raw.json"))
        source_bytes=z.read(base+"/synthetic-raw.json")
        original=m.decode(source_bytes); raw=copy.deepcopy(original)
        source_trace=m.decode(z.read("synthetic-record-trace.json"))[raw["metadata"]["caseId"]]
        p=m.decode(z.read(base+"/property-observation.json"));r=m.decode(z.read(base+"/expected-rental.json"))
        mapping={"version":m.MAPPING_VERSION,"csvSha256":m.sha256(z.read("RENTAL-MAPPING.csv")),"fieldInventorySha256":m.sha256(z.read("synthetic-field-inventory.json")),"transformationSpecSha256":m.sha256(z.read("TRANSFORMATION-SPEC.md"))}
        clean_orphan = case_number==18 and not negative
        if clean_orphan:
            raw["tables"]["Rental"]["checkout_settlements"].pop()
            r,_=m.derive_rental(raw)
        if drift:
            raw["tables"]["Property"]["rooms"][0]["status"]="RESERVED"
            p["currentRooms"][0]["status"]="RESERVED"
        if after_times:
            raw["metadata"]["serviceSnapshots"]=after_times
            p["extractedAt"]=after_times["Property"];r["extractedAt"]=after_times["Rental"]
        if after_coverage:
            p["coverageRows"]=[after_coverage]
            cols=("property_id","coverage_from","cutover_at","reconciled_at","attestation_id","state")
            raw["tables"]["Property"]["property_occupancy_coverage"]=[dict(zip(cols,[after_coverage[k] for k in ("propertyId","coverageFrom","cutoverAt","reconciledAt","attestationId","state")]))]
        meta=raw["metadata"];context={k:meta[k] for k in ("caseId","qaRunId","propertyId","coverageFrom","cutoverAt","serviceSnapshots")}
        context.update(action=action,phase=phase,descriptorVersion={"CHECK":1,"FREEZE_DRAIN":3,"FIRST_PROVISION":2}[action],sourceCandidates=dict.fromkeys(("Property","Rental"),meta["candidateSha"]),checkerCandidateSha="c"*40,rawProfile="SYNTHETIC_FIRST_AFTER_V1" if after_coverage else "SYNTHETIC_RAW_V1")
        payloads={}
        def put(name,data):
            name=suffix+name;payloads[name]=data;return dict(name=name,sha256=m.sha256(data))
        raw_bytes=m.canonical_bytes(raw) if after_times or after_coverage or clean_orphan or drift else source_bytes
        raw_ref=put("raw.json",raw_bytes);p_ref=put("property.json",m.canonical_bytes(p));r_ref=put("rental.json",m.canonical_bytes(r));proof=put("scope.txt",b"synthetic test review only; no independent runtime census")
        if not after_times and not after_coverage and not clean_orphan and not drift:
            assert p_ref['sha256']==m.sha256(z.read(base+"/property-observation.json"))
            assert r_ref['sha256']==m.sha256(z.read(base+"/expected-rental.json"))
        occurrences=m.validate_raw(raw,context);_,findings=m.derive_rental(raw)
        try:links=m.linked_candidates(raw,p,r,occurrences) if not findings else {}
        except m.Invalid:links={}
        orig={row["recordPointer"]:row for row in source_trace["records"]};trace=[];decisions=[]
        for ptr,(service,table,index,pk,row) in occurrences.items():
            prior=orig.get(ptr);prior=prior if prior and prior["rawRecordSha256"]==m.sha256(m.canonical_bytes(row)) else None;old_disposition=prior["disposition"] if prior else None;old_record=prior["recordDisposition"] if prior else None
            record_findings=sorted(k for k,v in findings.items() if ptr in v)
            target=links.get(ptr,[])
            if record_findings: disposition,reason="BLOCKED_RETAIN_RAW","DERIVED_FINDING"
            elif service=="Property" and table in ("properties","rooms") and (not target or old_record=="RETAIN_RAW_SCOPE_OR_UNRESOLVED"):
                disposition,reason="SCOPE_INPUT_RETAIN_RAW","SYNTHETIC_SCOPE_INPUT";decisions.append(dict(recordPointer=ptr,classification="SCOPE_INPUT",reasonCode=reason,proofRefs=[proof]))
            elif target:disposition,reason="LINKED_RETAIN_RAW","FULL_TUPLE_LINKED"
            else:
                # For F17/F18 the early digest/omission failure must precede trace
                # validation. Incomplete trace in this negative harness is allowed
                # only as a shape-valid submitted object, never as acceptance.
                disposition,reason="SCOPE_INPUT_RETAIN_RAW","UNVERIFIED_NEGATIVE_FIXTURE"
            trace.append(dict(service=service,table=table,ordinal=index,recordPointer=ptr,primaryKeyColumn=pk,primaryKey=row[pk],rawRecordSha256=m.sha256(m.canonical_bytes(row)),sourceDisposition=old_disposition,sourceRecordDisposition=old_record,recordDisposition=disposition,reasonCode=reason,links=target,recordFindings=record_findings))
        counts=dict(rawRecordCount=len(occurrences),traceRecordCount=len(occurrences),rawByTable={service:{table:len(rows) for table,rows in tables.items()} for service,tables in raw["tables"].items()},propertyOccupancyCount=len(p["occupancies"]),propertyOperationCount=len(p["operations"]),propertyCurrentRoomCount=len(p["currentRooms"]),propertyCoverageCount=len(p["coverageRows"]),projectionRowCount=len(r["occupancies"]))
        common=dict(schemaVersion=1,synthetic=True,normalizedSchemaVersion=1,context=context,mapping=mapping,raw=raw_ref,propertyObservation=p_ref)
        source=dict(archiveSha256=m.ARCHIVE_SHA,sourceMemberPath=base+"/synthetic-raw.json",sourceMemberSha256=m.sha256(source_bytes),derivative=dict(parentRawSha256=m.sha256(source_bytes),recipeId="synthetic-recheck") if after_times or after_coverage or clean_orphan or drift else None)
        anchor=dict(common,kind="BE60_REVIEW_ANCHOR",scope=dict(model="SYNTHETIC_PROVEN_EMPTY" if meta["scopeEvidence"]["verifiedEmptyModel"] else "SYNTHETIC_FIXTURE_SCOPE",metadataScopeSha256=m.sha256(m.canonical_bytes(meta["scopeEvidence"])),proofRefs=[proof],decisions=decisions),sourceEvidence=source)
        anchor_ref=put("anchor.json",m.canonical_bytes(anchor))
        binding=dict(common,kind="BE60_PROVENANCE_BINDING",reviewAnchor=anchor_ref,rentalProjection=r_ref,rentalFreezeFingerprint=m.fingerprint(r),counts=counts,recordTrace=trace,findings=[dict(code=k,sourcePointers=v) for k,v in findings.items()])
        if case_number==17 and negative:
            supplied=m.decode(z.read(base+"/submitted-provenance.json"));binding["raw"]=dict(raw_ref,sha256=supplied["rawBytesSha256"])
        elif case_number==18 and negative:
            submitted=z.read(base+"/submitted-rental.json");binding["rentalProjection"]=put("rental.json",submitted);binding["rentalFreezeFingerprint"]=m.fingerprint(m.decode(submitted))
        name=put("binding.json",m.canonical_bytes(binding))["name"]
        return payloads,name,anchor_ref["sha256"],context,binding


class FinanceClockObservationTests(unittest.TestCase):
    def linked_fixture(self):
        full = dict(property_id="p", room_id="r", contract_id="c",
                    occupancy_id="o", tenant_user_id="t", hold_id=None)
        release_full = {k:v for k,v in full.items() if k not in ("tenant_user_id","hold_id")}
        sql = "2026-11-03 00:00:00.000000"
        utc = "2026-11-03T00:00:00.000000Z"
        ack = dict(ackId="ack", contractId="c", operationId="f",
                   settlementId="s", status="COMPLETED",
                   committedAt="2026-11-03T00:00:00.000001Z")
        rows = [
            ("rental_property_activation_intents", dict(full, operation_id="a", status="ACKNOWLEDGED", contract_version=1, created_at=sql)),
            ("rental_contracts", dict(id="c", room_id="r", hold_id=None, tenant_profile_id="tp", status="ENDED", version=2)),
            ("tenant_profiles", dict(id="tp", user_id="t")),
            ("room_occupancy_history", dict(full, occupied_at=utc, released_at=utc)),
            ("room_lifecycle_operations", dict(full, operation_id="a", operation_type="OCCUPY", applied_at=utc, room_status="OCCUPIED")),
            ("checkout_settlements", dict(id="x", contract_id="c", handed_over_at=sql)),
            ("rental_property_release_intents", dict(release_full, operation_id="rel", finance_operation_id="f", status="ACKNOWLEDGED", created_at=sql, acknowledged_at=sql)),
            ("room_lifecycle_operations", dict(release_full, operation_id="rel", operation_type="RELEASE", tenant_user_id=None, hold_id=None, applied_at=utc, room_status="AVAILABLE")),
            ("rental_finance_operations", dict(operation_id="f", contract_id="c", operation_type="FINANCE_COMPLETION", settlement_id="s", ack_id="ack", ack_payload=ack, committed_at=sql)),
            ("rental_finance_completions", dict(operation_id="f", contract_id="c", checkout_id="x", settlement_id="s", completed_at=sql)),
        ]
        occurrences = {str(i): ("synthetic", table, i, "", row) for i,(table,row) in enumerate(rows)}
        p = dict(currentRooms=[], coverageRows=[], occupancies=[], operations=[])
        r = dict(occupancies=[dict(propertyId="p", roomId="r", contractId="c", occupancyId="o", tenantUserId="t", holdId=None, occupyOperationId="a", releaseOperationId="rel", occupiedAt=utc, releasedAt=utc, handedOverAt=utc, hasCheckout=True, releaseStatus="ACKNOWLEDGED")])
        raw = dict(metadata=dict(propertyId="p"))
        return raw, p, r, occurrences, rows, ack

    def test_linked_release_accepts_clock_skew_but_not_wrong_identity(self):
        raw, p, r, occurrences, rows, ack = self.linked_fixture()
        self.assertEqual(len(m.linked_candidates(raw,p,r,occurrences)), len(rows))
        ack["operationId"] = "wrong"
        with self.assertRaisesRegex(m.Invalid, "FINANCE_ACK_IDENTITY"):
            m.linked_candidates(raw,p,r,occurrences)
        ack["operationId"] = "f"
        ack["committedAt"] = "invalid"
        with self.assertRaises(m.Invalid):
            m.linked_candidates(raw,p,r,occurrences)

    def test_activation_created_at_clock_skew_does_not_override_durable_ack(self):
        for created in ("2026-11-02 23:59:59.999999", "2026-11-03 00:00:00.000000",
                        "2026-11-03 00:00:00.000001"):
            with self.subTest(created=created):
                raw, p, r, occurrences, rows, _ = self.linked_fixture()
                rows[0][1]["created_at"] = created
                self.assertEqual(len(m.linked_candidates(raw,p,r,occurrences)), len(rows))

    def test_activation_created_at_malformed_still_blocks(self):
        for created in (None, "invalid", "2026-11-03 00:00:00.0000001"):
            with self.subTest(created=created), self.assertRaises(m.Invalid):
                raw, p, r, occurrences, rows, _ = self.linked_fixture()
                rows[0][1]["created_at"] = created
                m.linked_candidates(raw,p,r,occurrences)

    def test_activation_clock_skew_does_not_relax_ack_or_version(self):
        for field, value, table_index, code in (
                ("applied_at", "2026-11-03T00:00:00.000001Z", 4, "OCCUPY_ACK_MISMATCH"),
                ("contract_version", 3, 0, "ACTIVATION_VERSION_OR_STATE"),
                ("status", "PENDING", 0, "ACTIVATION_VERSION_OR_STATE")):
            with self.subTest(field=field), self.assertRaisesRegex(m.Invalid, code):
                raw, p, r, occurrences, rows, _ = self.linked_fixture()
                rows[0][1]["created_at"] = "2026-11-03 00:00:00.000001"
                rows[table_index][1][field] = value
                m.linked_candidates(raw,p,r,occurrences)

    def test_historical_handover_interval_retains_microsecond_guard(self):
        for handed in ("2026-01-02T01:00:00.123455Z", "2026-01-02T05:00:00.123457Z"):
            with self.subTest(handed=handed):
                p, r = fixture()
                r["occupancies"][0]["handedOverAt"] = handed
                report = m.check(p,r)
                self.assertEqual(report["comparison"], "MISMATCH")
                self.assertIn("INVALID_HANDOVER_INTERVAL", report["findings"])



class ProvenanceReviewTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        import os
        path=os.environ.get("BE60_REVIEW_ARCHIVE")
        if not path:raise unittest.SkipTest("Exact external review archive not supplied; archive regression NOT RUN")
        cls.archive=Path(path).read_bytes()
        if m.sha256(cls.archive)!=m.ARCHIVE_SHA:raise AssertionError("wrong review archive")

    def validate(self, case, mutate=None):
        files,name,anchor,ctx,binding=review_fixture(self.archive,case)
        if mutate:mutate(files,binding)
        files[name]=m.canonical_bytes(binding)
        return m.validate_reconciliation_bundle(files.__getitem__,name,anchor,"c"*40,self.archive,ctx)

    def test_raw_historical_handover_inversion_still_has_finding(self):
        import zipfile
        from datetime import timedelta
        with zipfile.ZipFile(io.BytesIO(self.archive)) as z:
            raw = m.decode(z.read("fixtures/01-occupy-release/synthetic-raw.json"))
        rental = raw["tables"]["Rental"]
        for table, delta in (("rental_property_activation_intents", -1),
                             ("rental_property_release_intents", 1)):
            with self.subTest(table=table):
                sample = copy.deepcopy(raw)
                at = m.instant(m.sql_utc(rental[table][0]["acknowledged_at"]))
                handed = (at+timedelta(microseconds=delta)).replace(tzinfo=None)
                sample["tables"]["Rental"]["checkout_settlements"][0]["handed_over_at"] = handed.isoformat(sep=" ",timespec="microseconds")
                _, findings = m.derive_rental(sample)
                self.assertIn("INVALID_TIME_ORDER", findings)
                self.assertIn("/tables/Rental/checkout_settlements/0", findings["INVALID_TIME_ORDER"])

    def test_r01_fixture17_digest(self):
        with self.assertRaisesRegex(m.Invalid,"^RAW_SHA256_MISMATCH$"):self.validate(17)

    def test_r02_fixture18_omission(self):
        with self.assertRaisesRegex(m.Invalid,"^ANOMALY_NOT_CARRIED_FORWARD:ORPHAN_RENTAL_CHECKOUT$"):self.validate(18)

    def test_r05_raw_bytes_changed(self):
        with self.assertRaisesRegex(m.Invalid,"^RAW_SHA256_MISMATCH$"):
            self.validate(1,lambda files,b:files.__setitem__(b['raw']['name'],files[b['raw']['name']]+b'\n'))

    def test_r06_projection_bytes_changed(self):
        with self.assertRaisesRegex(m.Invalid,"^PROJECTION_SHA256_MISMATCH$"):
            self.validate(1,lambda files,b:files.__setitem__(b['rentalProjection']['name'],files[b['rentalProjection']['name']]+b'\n'))

    def test_r09_wrong_fingerprint(self):
        with self.assertRaisesRegex(m.Invalid,"^FINGERPRINT_MISMATCH$"):
            self.validate(1,lambda files,b:b.__setitem__('rentalFreezeFingerprint','0'*64))

    def test_r09_wrong_count(self):
        with self.assertRaisesRegex(m.Invalid,"^COUNTS_MISMATCH$"):
            self.validate(1,lambda files,b:b['counts'].__setitem__('projectionRowCount',999))

    def test_r14_clean_first_two(self):
        for case in (1,2):
            with self.subTest(case=case):self.assertEqual(self.validate(case)[3]['comparison'],'MATCHED_OBSERVATIONS')

    def test_r16_empty_proof(self):
        self.assertEqual(self.validate(8)[3]['comparison'],'MATCHED_OBSERVATIONS')

    def run_cli(self,case,mutate=None):
        files,name,anchor,ctx,binding=review_fixture(self.archive,case)
        if mutate:mutate(files,binding)
        files[name]=m.canonical_bytes(binding)
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp)
            for key,value in files.items():(root/key).write_bytes(value)
            archive=root/"review.zip";archive.write_bytes(self.archive)
            args=["check","--bundle",temp,"--binding",name,"--anchor-sha256",anchor,"--checker-candidate","c"*40,"--review-archive",str(archive)]
            out,err=io.StringIO(),io.StringIO()
            with contextlib.redirect_stdout(out),contextlib.redirect_stderr(err):code=m.main(args)
            return code,out.getvalue(),err.getvalue()

    def test_r01_r02_actual_cli_exit(self):
        for case,reason in ((17,"RAW_SHA256_MISMATCH"),(18,"ANOMALY_NOT_CARRIED_FORWARD:ORPHAN_RENTAL_CHECKOUT")):
            with self.subTest(case=case):
                code,out,err=self.run_cli(case);self.assertEqual(code,2);self.assertEqual(out,"");self.assertIn(reason,err)

    def test_r01_r02_corrected_controls(self):
        import zipfile,io
        files,name,pin,ctx,b=review_fixture(self.archive,17,negative=False)
        self.assertEqual(m.validate_reconciliation_bundle(files.__getitem__,name,pin,"c"*40,self.archive,ctx)[3]["comparison"],"MATCHED_OBSERVATIONS")
        def restore(files,b):
            with zipfile.ZipFile(io.BytesIO(self.archive)) as z:
                expected=z.read("fixtures/18-projection-omits-anomaly/expected-rental.json")
            files[b["rentalProjection"]["name"]]=expected;b["rentalProjection"]["sha256"]=m.sha256(expected);b["rentalFreezeFingerprint"]=m.fingerprint(m.decode(expected))
        with self.assertRaisesRegex(m.Invalid,"^RENTAL_REPORTED_BLOCKERS:ORPHAN_RENTAL_CHECKOUT$"):
            self.validate(18,restore)


    def test_r03_missing_raw(self):
        with self.assertRaisesRegex(m.Invalid,"BINDING_SCHEMA"):
            self.validate(1,lambda files,b:b.pop("raw"))
        code,out,err=self.run_cli(1,lambda files,b:files.pop(b["raw"]["name"]));self.assertEqual(code,2);self.assertEqual(out,"")

    def test_r04_missing_independent_pin(self):
        files,name,pin,ctx,b=review_fixture(self.archive,1)
        with self.assertRaisesRegex(m.Invalid,"TRUSTED_ANCHOR_REQUIRED"):
            m.validate_reconciliation_bundle(files.__getitem__,name,None,"c"*40,self.archive,ctx)
        with contextlib.redirect_stderr(io.StringIO()):self.assertEqual(m.main(["check","--property","unused","--rental","unused"]),2)

    def test_r07_rehash_cannot_self_authorize(self):
        def mutate(files,b):
            raw=m.decode(files[b["raw"]["name"]]);raw["tables"]["Rental"]["checkout_settlements"].pop()
            files[b["raw"]["name"]]=m.canonical_bytes(raw);b["raw"]["sha256"]=m.sha256(files[b["raw"]["name"]])
            anchor=m.decode(files[b["reviewAnchor"]["name"]]);anchor["raw"]=b["raw"]
            files[b["reviewAnchor"]["name"]]=m.canonical_bytes(anchor);b["reviewAnchor"]["sha256"]=m.sha256(files[b["reviewAnchor"]["name"]])
        with self.assertRaisesRegex(m.Invalid,"TRUSTED_ANCHOR_MISMATCH"):self.validate(18,mutate)

    def test_r08_duplicate_trace_replaces_ordinal(self):
        def mutate(files,b):b["recordTrace"][0]=copy.deepcopy(b["recordTrace"][1])
        with self.assertRaisesRegex(m.Invalid,"RAW_TRACE_MULTIPLICITY"):self.validate(1,mutate)

    def test_r09_schema_type_and_property_digest(self):
        mutations=[(lambda f,b:b["counts"].__setitem__("rawRecordCount",True),"BINDING_SCHEMA"),(lambda f,b:b.__setitem__("unexpected",True),"BINDING_SCHEMA"),(lambda f,b:b["propertyObservation"].__setitem__("sha256","0"*64),"ANCHOR_BINDING_MISMATCH")]
        for mutation,code in mutations:
            with self.subTest(code=code),self.assertRaisesRegex(m.Invalid,code):self.validate(1,mutation)

    def test_r10_dangling_and_wrong_link(self):
        for pointer in ("/occupancies/999","/operations/0"):
            def mutate(files,b):
                trace=next(x for x in b["recordTrace"] if any(l["view"]=="Rental" for l in x["links"]))
                link=next(l for l in trace["links"] if l["view"]=="Rental");link["pointer"]=pointer
            with self.subTest(pointer=pointer),self.assertRaisesRegex(m.Invalid,"TRACE_LINK_MISMATCH"):self.validate(1,mutate)
        with self.assertRaisesRegex(m.Invalid,"RAW_TRACE_IDENTITY"):
            self.validate(1,lambda f,b:b["recordTrace"][0].__setitem__("rawRecordSha256","0"*64))
        def wrong_existing(files,b):
            link=next(l for t in b["recordTrace"] for l in t["links"] if l["view"]=="Rental" and l["pointer"]=="/occupancies/0")
            link["pointer"]="/occupancies/1"
        with self.assertRaisesRegex(m.Invalid,"TRACE_LINK_MISMATCH"):self.validate(7,wrong_existing)

    def test_r11_unresolved_cannot_be_out_of_scope(self):
        def mutate(files,b):
            trace=next(t for t in b["recordTrace"] if t["sourceRecordDisposition"]=="RETAIN_RAW_SCOPE_OR_UNRESOLVED")
            trace["recordDisposition"]="OUTSIDE_COMPARISON_RETAIN_RAW"
        with self.assertRaisesRegex(m.Invalid,"RECORD_DISPOSITION_MISMATCH"):self.validate(1,mutate)

    def test_r12_pinned_schema_mapping_and_versions(self):
        for key,value in (("schemaVersion",2),("normalizedSchemaVersion",2),("mapping",{})):
            with self.subTest(key=key),self.assertRaisesRegex(m.Invalid,"BINDING_SCHEMA"):
                self.validate(1,lambda f,b:b.__setitem__(key,value))

    def test_r13_context_pins(self):
        files,name,pin,ctx,b=review_fixture(self.archive,1)
        for key,value in (("qaRunId","wrong"),("propertyId","00000000-0000-0000-0000-000000000099"),("coverageFrom","2026-11-02T00:00:00.000001Z"),("phase","after"),("serviceSnapshots",{}),("sourceCandidates",{})):
            with self.subTest(key=key),self.assertRaisesRegex(m.Invalid,"CONTEXT_BINDING_MISMATCH"):
                m.validate_reconciliation_bundle(files.__getitem__,name,pin,"c"*40,self.archive,dict(ctx,**{key:value}))
        with self.assertRaisesRegex(m.Invalid,"CONTEXT_BINDING_MISMATCH"):
            m.validate_reconciliation_bundle(files.__getitem__,name,pin,"d"*40,self.archive,ctx)

    def test_r15_empty_and_unresolved(self):
        for case,reason in ((9,"UNPROVEN_EMPTY_MEMBERSHIP"),(10,"OCCUPY_ACK_NOT_RECONCILED"),(11,"UNKNOWN_OCCUPY_OUTCOME"),(13,"LEGACY_HANDOVER_UNKNOWN")):
            with self.subTest(case=case),self.assertRaisesRegex(m.Invalid,reason):self.validate(case)

    def test_r32_original_twenty_fixtures_projection_and_gate(self):
        import zipfile,io
        with zipfile.ZipFile(io.BytesIO(self.archive)) as z:
            index=m.decode(z.read("fixtures/index.json"))["cases"]
            for i,case in enumerate(index,1):
                root="fixtures/"+case["caseId"]+"/"
                view,_=m.derive_rental(m.decode(z.read(root+"synthetic-raw.json")))
                self.assertEqual(m.canonical_bytes(view),z.read(root+"expected-rental.json"))
                with self.subTest(case=i):
                    if case["expectedCheckerExit"]==0 and i not in (17,18):self.assertEqual(self.validate(i)[3]["comparison"],"MATCHED_OBSERVATIONS")
                    else:
                        with self.assertRaises(m.Invalid):self.validate(i)

    def test_r33_bad_json_and_unsafe_path(self):
        for raw in (b'{"x":1,"x":2}',b'{"x":NaN}',b'\xff',b'{'):
            with self.subTest(raw=raw),self.assertRaises(m.Invalid):m.decode(raw)
        with tempfile.TemporaryDirectory() as temp:
            with self.assertRaisesRegex(m.Invalid,"ARTIFACT_NAME"):m.artifact_reader(temp)("../escape.json")


if __name__ == "__main__":
    unittest.main()

