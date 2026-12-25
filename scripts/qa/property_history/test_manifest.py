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
                status = m.main(["check", "--property", str(pp), "--rental", str(rp)])
                run.assert_not_called()
            return status, json.loads(out.getvalue())

    def test_check_cli_matching_offline(self):
        status, result = self.run_check(*fixture())
        self.assertEqual(status, 0)
        self.assertEqual(result["comparison"], "MATCHED_OBSERVATIONS")
        self.assertEqual(result["attestation"], "NOT_AUTHORIZED")
        self.assertEqual(len(result["inputSha256"]["property"]), 64)

    def test_check_cli_mismatch_offline(self):
        p, r = fixture()
        r["occupancies"] = []
        status, result = self.run_check(p, r)
        self.assertEqual(status, 2)
        self.assertIn("MISSING_RENTAL_OCCUPANCY", result["findings"])
        self.assertNotIn(T, json.dumps(result))


if __name__ == "__main__":
    unittest.main()

