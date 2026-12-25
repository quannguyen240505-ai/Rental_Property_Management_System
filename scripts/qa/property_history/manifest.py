"""Read-only Property V14 observation export and offline reconciliation.

No provisioning, revocation, migration, or production API. Python 3.10+ stdlib.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path
from uuid import UUID

VERSION = 1
MAX_BYTES = 32 * 1024 * 1024
MAX_ROWS = 20_000
QA_PORT = 3308
QA_SCHEMA = re.compile(r"(?:rental_property_test_db|rental_property_history_qa_[a-z0-9_]{1,30})\Z")
RUN_ID = re.compile(r"[A-Za-z0-9_-]{1,64}\Z")
SHA = re.compile(r"[0-9a-f]{40}\Z")
INSTANT = re.compile(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,6})?Z\Z")
EVIDENCE_ROOT = r"F:\Rental_Workspace\Evidence"
DATA_ROOT = "f:/rental_workspace/infrastructure/mysql_qa_3308/"
ROOM_STATES = {"AVAILABLE", "RESERVED_PENDING", "RESERVED", "OCCUPIED"}


class Invalid(ValueError):
    """Malformed or unsafe inputs; messages must not contain raw identity data."""


def need(ok, code):
    if not ok:
        raise Invalid(code)


def uuid(value, field="UUID"):
    need(isinstance(value, str), field)
    try:
        parsed = UUID(value)
    except (ValueError, AttributeError):
        raise Invalid(field) from None
    # Deliberately conservative: exact canonical lowercase, no hidden normalization.
    need(str(parsed) == value, field)
    return value


def instant(value, field="UTC_INSTANT"):
    need(isinstance(value, str) and INSTANT.fullmatch(value), field)
    try:
        return datetime.fromisoformat(value[:-1] + "+00:00")
    except ValueError:
        raise Invalid(field) from None


def optional_time(value, field):
    return None if value is None else instant(value, field)


def optional_uuid(value, field):
    return None if value is None else uuid(value, field)


def require(obj, fields, code):
    need(isinstance(obj, dict) and set(fields) <= obj.keys(), code)
    return obj


def rows(obj, field):
    val = obj.get(field)
    need(isinstance(val, list) and all(isinstance(x, dict) for x in val), field)
    return val


def canonical_dir(path):
    need(isinstance(path, str), "QA_DATADIR")
    p = path.replace("\\", "/").rstrip("/").lower()
    need(p.startswith(DATA_ROOT) and p == DATA_ROOT + "data", "QA_DATADIR")
    return p


def metadata(obj, service):
    require(obj, ("schemaVersion", "service", "qaRunId", "candidateSha", "propertyId",
                  "coverageFrom", "cutoverAt", "extractedAt", "observationOnly"), "METADATA_FIELDS")
    need(type(obj["schemaVersion"]) is int and obj["schemaVersion"] == VERSION, "SCHEMA_VERSION")
    need(obj["service"] == service and obj["observationOnly"] is True, "SERVICE_OR_MODE")
    need(isinstance(obj["qaRunId"], str) and RUN_ID.fullmatch(obj["qaRunId"]), "RUN_ID")
    need(isinstance(obj["candidateSha"], str) and SHA.fullmatch(obj["candidateSha"]), "CANDIDATE_SHA")
    uuid(obj["propertyId"], "PROPERTY_ID")
    start, end, extracted = (instant(obj[k], k) for k in ("coverageFrom", "cutoverAt", "extractedAt"))
    need(start <= end <= extracted, "COVERAGE_TIME_ORDER")
    return start, end


def build_query(property_id, schema, datadir):
    """Only SET SESSION, read-only transaction, SELECT, COMMIT. No SQL supplied by callers."""
    uuid(property_id, "PROPERTY_ID")
    need(isinstance(schema, str) and QA_SCHEMA.fullmatch(schema), "QA_SCHEMA")
    datadir = canonical_dir(datadir)
    # Hex literal avoids SQL string escaping for directory value.
    directory_literal = "CONVERT(0x" + datadir.encode("utf-8").hex() + " USING utf8mb4)"
    normalized = "LOWER(TRIM(TRAILING '/' FROM REPLACE(@@datadir, CHAR(92), '/')))"
    guard = f"(@@port={QA_PORT} AND DATABASE()='{schema}' AND {normalized}={directory_literal})"
    p = f"'{property_id}'"
    queries = [
        "SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ",
        "START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY",
        f"""SELECT JSON_OBJECT('kind','meta','port',@@port,'schema',DATABASE(),
            'datadir',{normalized},'guard',IF({guard},1,0),
            'extractedAt',DATE_FORMAT(UTC_TIMESTAMP(6),'%Y-%m-%dT%H:%i:%s.%fZ'))""",
        f"""SELECT JSON_OBJECT('kind','property','propertyId',LOWER(BIN_TO_UUID(id)))
            FROM properties WHERE id=UUID_TO_BIN({p}) AND {guard}""",
        f"""SELECT JSON_OBJECT('kind','room','roomId',LOWER(BIN_TO_UUID(id)),
            'propertyId',LOWER(BIN_TO_UUID(property_id)),'status',status)
            FROM rooms WHERE property_id=UUID_TO_BIN({p}) AND {guard} ORDER BY id LIMIT {MAX_ROWS + 1}""",
        f"""SELECT JSON_OBJECT('kind','occupancy','occupancyId',occupancy_id,
            'contractId',contract_id,'propertyId',property_id,'roomId',room_id,
            'tenantUserId',tenant_user_id,'holdId',hold_id,'occupiedAt',occupied_at,'releasedAt',released_at)
            FROM room_occupancy_history WHERE LOWER(property_id)={p} AND {guard} ORDER BY occupancy_id LIMIT {MAX_ROWS + 1}""",
        f"""SELECT JSON_OBJECT('kind','operation','operationId',operation_id,'operationType',operation_type,
            'occupancyId',occupancy_id,'contractId',contract_id,'propertyId',property_id,'roomId',room_id,
            'tenantUserId',tenant_user_id,'holdId',hold_id,'roomStatus',room_status,'appliedAt',applied_at)
            FROM room_lifecycle_operations WHERE LOWER(property_id)={p} AND {guard} ORDER BY operation_id LIMIT {MAX_ROWS + 1}""",
        f"""SELECT JSON_OBJECT('kind','coverage','propertyId',LOWER(BIN_TO_UUID(property_id)),
            'coverageFrom',coverage_from,'cutoverAt',cutover_at,'reconciledAt',reconciled_at,
            'attestationId',attestation_id,'state',state)
            FROM property_occupancy_coverage WHERE property_id=UUID_TO_BIN({p}) AND {guard}""",
        "COMMIT",
        "SELECT JSON_OBJECT('kind','end')",
    ]
    return ";\n".join(queries) + ";"


def unique_fields(pairs):
    result = {}
    for k, v in pairs:
        need(k not in result, "DUPLICATE_JSON_KEY")
        result[k] = v
    return result


def decode(raw):
    def reject_constant(_):
        raise Invalid("INVALID_JSON_CONSTANT")
    try:
        return json.loads(raw, object_pairs_hook=unique_fields, parse_constant=reject_constant)
    except (json.JSONDecodeError, UnicodeError, RecursionError):
        raise Invalid("INVALID_JSON") from None


def parse_export(raw, *, property_id, schema, datadir, run_id, candidate_sha, coverage_from, cutover_at):
    need(len(raw) <= MAX_BYTES, "EXPORT_TOO_LARGE")
    entries = [decode(x) for x in raw.splitlines() if x.strip()]
    need(len(entries) >= 2 and all(isinstance(x, dict) for x in entries), "INCOMPLETE_EXPORT")
    first, last = entries[0], entries[-1]
    need(first.get("kind") == "meta" and last == {"kind": "end"}, "INCOMPLETE_EXPORT")
    need(first.get("guard") == 1 and first.get("port") == QA_PORT
         and first.get("schema") == schema
         and canonical_dir(first.get("datadir")) == canonical_dir(datadir), "QA_TARGET_MISMATCH")
    groups = {k: [] for k in ("property", "room", "occupancy", "operation", "coverage")}
    for entry in entries[1:-1]:
        k = entry.get("kind")
        need(isinstance(k, str) and k in groups, "UNEXPECTED_EXPORT_ROW")
        groups[k].append({key: value for key, value in entry.items() if key != "kind"})
    need(all(len(group) <= MAX_ROWS for group in groups.values()), "ROW_LIMIT_EXCEEDED")
    need(groups["property"] == [{"propertyId": property_id}], "PROPERTY_NOT_FOUND_OR_DUPLICATE")
    obj = dict(schemaVersion=VERSION, service="Property", qaRunId=run_id, candidateSha=candidate_sha,
               propertyId=property_id, coverageFrom=coverage_from, cutoverAt=cutover_at,
               extractedAt=first.get("extractedAt"), observationOnly=True, propertyExists=True,
               qaTarget={"port": QA_PORT, "schema": schema, "datadir": canonical_dir(datadir)},
               currentRooms=groups["room"], occupancies=groups["occupancy"],
               operations=groups["operation"], coverageRows=groups["coverage"])
    metadata(obj, "Property")
    return obj


ID_FIELDS = ("occupancyId", "contractId", "propertyId", "roomId", "tenantUserId", "holdId")
OCC_FIELDS = ID_FIELDS + ("occupiedAt", "releasedAt")
OP_FIELDS = ID_FIELDS + ("operationId", "operationType", "roomStatus", "appliedAt")
RENTAL_FIELDS = OCC_FIELDS + ("contractStatus", "activationStatus", "occupyOperationId",
                              "releaseStatus", "releaseOperationId", "hasCheckout", "handedOverAt")


def identity(row, property_id, *, release=False):
    for key in ("occupancyId", "contractId", "propertyId", "roomId"):
        uuid(row[key], key)
    need(row["propertyId"] == property_id, "PROPERTY_IDENTITY_MISMATCH")
    if release:
        need(row["tenantUserId"] is None and row["holdId"] is None, "RELEASE_IDENTITY_SHAPE")
    else:
        uuid(row["tenantUserId"], "tenantUserId")
        optional_uuid(row["holdId"], "holdId")


def check(property_manifest, rental_manifest):
    """Conservative first-provisioning precheck. No output can authorize attestation."""
    p, r = property_manifest, rental_manifest
    start, end = metadata(p, "Property")
    rstart, rend = metadata(r, "Rental")
    need(p["qaRunId"] == r["qaRunId"] and p["propertyId"] == r["propertyId"]
         and (start, end) == (rstart, rend), "MANIFEST_SCOPE_MISMATCH")
    prop_id = p["propertyId"]
    need(p.get("propertyExists") is True, "PROPERTY_NOT_FOUND")
    target = require(p.get("qaTarget"), ("port", "schema", "datadir"), "QA_TARGET")
    need(target["port"] == QA_PORT and isinstance(target["schema"], str)
         and QA_SCHEMA.fullmatch(target["schema"]), "QA_TARGET")
    canonical_dir(target["datadir"])
    findings = {}

    def flag(code):
        findings[code] = findings.get(code, 0) + 1

    def parse_occupancies(manifest, rental=False):
        result, selected = {}, {}
        contracts, holds = set(), set()
        for row in rows(manifest, "occupancies"):
            require(row, RENTAL_FIELDS if rental else OCC_FIELDS, "OCCUPANCY_FIELDS")
            identity(row, prop_id)
            occ, rel = instant(row["occupiedAt"]), optional_time(row["releasedAt"], "releasedAt")
            key = row["occupancyId"]
            if key in result:
                flag("DUPLICATE_OCCUPANCY")
            if row["contractId"] in contracts:
                flag("DUPLICATE_CONTRACT")
            contracts.add(row["contractId"])
            if row["holdId"] is not None:
                if row["holdId"] in holds:
                    flag("DUPLICATE_HOLD")
                holds.add(row["holdId"])
            if rel is not None and rel < occ:
                flag("INVALID_INTERVAL")
            if occ > end or (rel is not None and rel > end):
                flag("POST_CUTOVER_OCCUPANCY_WRITE")
            record = (row, occ, rel)
            result[key] = record
            # Retain release exactly at coverageFrom for ACK integrity (matches V14).
            if rel is None or rel >= start:
                selected[key] = record
        by_room = {}
        for row, occ, rel in selected.values():
            if rel is None or rel > occ:
                by_room.setdefault(row["roomId"], []).append((occ, rel))
        for intervals in by_room.values():
            previous = None
            for occ, rel in sorted(intervals, key=lambda t: t[0]):
                if previous is not None and (previous[1] is None or occ < previous[1]):
                    flag("OVERLAPPING_OCCUPANCY")
                previous = (occ, rel)
        return result, selected

    pall, pscope = parse_occupancies(p)
    rall, rscope = parse_occupancies(r, rental=True)
    if rows(p, "coverageRows"):
        flag("EXISTING_COVERAGE_REQUIRES_SEPARATE_WORKFLOW")
    blockers = r.get("blockingFindings")
    need(isinstance(blockers, list) and all(isinstance(x, str) and x for x in blockers),
         "RENTAL_BLOCKING_FINDINGS")
    if blockers:
        findings["RENTAL_REPORTED_BLOCKERS"] = len(blockers)

    current = {}
    for row in rows(p, "currentRooms"):
        require(row, ("roomId", "propertyId", "status"), "ROOM_FIELDS")
        room = uuid(row["roomId"], "roomId")
        need(uuid(row["propertyId"]) == prop_id and isinstance(row["status"], str)
             and row["status"] in ROOM_STATES, "CURRENT_ROOM_IDENTITY_OR_STATUS")
        if room in current:
            flag("DUPLICATE_CURRENT_ROOM")
        current[room] = row["status"]
    open_rooms = {row["roomId"] for row, _, rel in pall.values() if rel is None}
    for room in open_rooms:
        if current.get(room) != "OCCUPIED":
            flag("OPEN_LEDGER_CURRENT_ROOM_MISMATCH")
    for room, status in current.items():
        if status == "OCCUPIED" and room not in open_rooms:
            flag("CURRENT_OCCUPIED_WITHOUT_LEDGER")

    operation_ids, by_occ = set(), {}
    for op in rows(p, "operations"):
        require(op, OP_FIELDS, "OPERATION_FIELDS")
        typ = op["operationType"]
        need(typ in ("OCCUPY", "RELEASE"), "OPERATION_TYPE")
        identity(op, prop_id, release=typ == "RELEASE")
        op_id = uuid(op["operationId"], "operationId")
        at = instant(op["appliedAt"], "appliedAt")
        if op_id in operation_ids:
            flag("DUPLICATE_OPERATION")
        operation_ids.add(op_id)
        if at > end:
            flag("POST_CUTOVER_OPERATION")
        if op["occupancyId"] not in pscope and at >= start:
            flag("ORPHAN_OPERATION_IN_SCOPE")
        by_occ.setdefault(op["occupancyId"], []).append((op, at))

    def acknowledged(row, occupied, released, ops):
        occs = [(o, t) for o, t in ops if o["operationType"] == "OCCUPY"]
        rels = [(o, t) for o, t in ops if o["operationType"] == "RELEASE"]
        if len(occs) != 1 or len(rels) != (0 if released is None else 1):
            flag("ACK_CARDINALITY")
            return None, None
        o, at = occs[0]
        if any(o[k] != row[k] for k in ID_FIELDS) or at != occupied or o["roomStatus"] != "OCCUPIED":
            flag("OCCUPY_ACK_MISMATCH")
        release_id = None
        if rels:
            o2, at2 = rels[0]
            if any(o2[k] != row[k] for k in ID_FIELDS[:4]) or at2 != released or o2["roomStatus"] != "AVAILABLE":
                flag("RELEASE_ACK_MISMATCH")
            release_id = o2["operationId"]
        return o["operationId"], release_id

    for key in pscope.keys() - rscope.keys():
        flag("MISSING_RENTAL_OCCUPANCY")
    for key in rscope.keys() - pscope.keys():
        flag("MISSING_PROPERTY_OCCUPANCY")

    for key, (row, occ, rel) in pscope.items():
        occupy_id, release_id = acknowledged(row, occ, rel, by_occ.get(key, []))
        if key not in rscope:
            continue
        rr, ro, rl = rscope[key]
        if any(rr[k] != row[k] for k in ID_FIELDS) or (occ, rel) != (ro, rl):
            flag("CROSS_SERVICE_IDENTITY_OR_TIME_MISMATCH")
        if uuid(rr["occupyOperationId"], "occupyOperationId") != occupy_id:
            flag("RENTAL_OCCUPY_OPERATION_MISMATCH")
        if optional_uuid(rr["releaseOperationId"], "releaseOperationId") != release_id:
            flag("RENTAL_RELEASE_OPERATION_MISMATCH")

    for row, occ, rel in rscope.values():
        need(isinstance(row["hasCheckout"], bool), "CHECKOUT_PRESENCE")
        handed = optional_time(row["handedOverAt"], "handedOverAt")
        uuid(row["occupyOperationId"], "occupyOperationId")
        release_id = optional_uuid(row["releaseOperationId"], "releaseOperationId")
        if row["activationStatus"] != "ACKNOWLEDGED" or row["contractStatus"] not in ("ACTIVE", "ENDED"):
            flag("UNSETTLED_ACTIVATION")
        if row["hasCheckout"] != (handed is not None):
            flag("MISSING_OR_INCONSISTENT_HANDOVER")
        if handed is not None and (handed < occ or handed > end or (rel is not None and handed > rel)):
            flag("INVALID_HANDOVER_INTERVAL")
        if rel is not None:
            if row["contractStatus"] != "ENDED" or handed is None or row["releaseStatus"] != "ACKNOWLEDGED" or release_id is None:
                flag("UNSETTLED_RELEASE")
        elif row["releaseStatus"] is not None or release_id is not None or row["contractStatus"] == "ENDED":
            # Conservative fixture preflight: legitimate unresolved finance/release needs human disposition.
            flag("UNSETTLED_RELEASE")

    return {
        "schemaVersion": VERSION,
        "mode": "OFFLINE_FIRST_PROVISIONING_PRECHECK",
        "comparison": "MISMATCH" if findings else "MATCHED_OBSERVATIONS",
        "attestation": "NOT_AUTHORIZED",
        "mandatoryUnverified": ["historical_membership_completeness", "all_writer_fence_and_drain",
                                "snapshot_provenance_and_no_drift", "candidate_and_operator_approval"],
        "counts": {"propertyOccupancies": len(pall), "rentalOccupancies": len(rall),
                   "propertyInScope": len(pscope), "rentalInScope": len(rscope),
                   "propertyCurrentRooms": len(current)},
        "findings": dict(sorted(findings.items())),
    }


def load_manifest(path):
    with open(path, "rb") as f:
        data = f.read(MAX_BYTES + 1)
    need(len(data) <= MAX_BYTES, "MANIFEST_TOO_LARGE")
    return decode(data), hashlib.sha256(data).hexdigest()


def write_evidence(path, data):
    # Approved existing F: evidence tree only, no symlink escaping, no overwrite.
    need(os.name == "nt", "WINDOWS_F_EVIDENCE_REQUIRED")
    root = Path(EVIDENCE_ROOT).resolve(strict=True)
    dest = Path(path)
    need(dest.is_absolute() and re.fullmatch(r"[A-Za-z0-9_.-]+\.json", dest.name), "EVIDENCE_PATH")
    parent = dest.parent.resolve(strict=True)
    need(parent.is_relative_to(root) and root.drive.lower() == "f:", "EVIDENCE_PATH")
    data_bytes = (json.dumps(data, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8")
    need(len(data_bytes) <= MAX_BYTES, "EVIDENCE_TOO_LARGE")
    # 'xb' refuses existing file; resolve parent before opening.
    with (parent / dest.name).open("xb") as f:
        f.write(data_bytes)
    print("Evidence SHA256:", hashlib.sha256(data_bytes).hexdigest())


def export(args):
    need(args.confirm_qa_read_only, "QA_APPROVAL_REQUIRED")
    need(os.name == "nt", "WINDOWS_QA_ONLY")
    need(re.fullmatch(r"[A-Za-z0-9_]{1,32}", args.user) and args.user.lower() != "root",
         "DEDICATED_READ_ONLY_USER_REQUIRED")
    need(Path(args.mysql).is_absolute() and Path(args.mysql).name.lower() == "mysql.exe"
         and Path(args.mysql).is_file(), "MYSQL_EXE_REQUIRED")
    # Validate metadata and output before opening a database session.
    metadata(dict(schemaVersion=VERSION, service="Property", qaRunId=args.run_id,
                  candidateSha=args.candidate_sha, propertyId=args.property_id,
                  coverageFrom=args.coverage_from, cutoverAt=args.cutover_at,
                  extractedAt=datetime.now(timezone.utc).isoformat(timespec="microseconds").replace("+00:00", "Z"),
                  observationOnly=True), "Property")
    root = Path(EVIDENCE_ROOT).resolve(strict=True)
    dest = Path(args.out)
    need(dest.is_absolute() and re.fullmatch(r"[A-Za-z0-9_.-]+\.json", dest.name)
         and dest.parent.resolve(strict=True).is_relative_to(root)
         and root.drive.lower() == "f:" and not dest.exists(), "EVIDENCE_PATH")
    sql = build_query(args.property_id, args.schema, args.expected_datadir)
    env = dict(os.environ)
    env.pop("MYSQL_PWD", None)
    env.pop("MYSQL_TEST_LOGIN_FILE", None)
    cmd = [args.mysql, "--no-defaults", "--no-login-paths", "--protocol=TCP", "--host=127.0.0.1",
           f"--port={QA_PORT}", f"--user={args.user}", "--password", f"--database={args.schema}",
           "--default-character-set=utf8mb4", "--batch", "--raw", "--skip-column-names",
           "--connect-timeout=10", "--execute", sql]
    # Interactive password prompt via inherited terminal; no password in args or files.
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, env=env, timeout=120, check=False)
    need(proc.returncode == 0, "MYSQL_READ_ONLY_EXPORT_FAILED")
    manifest = parse_export(proc.stdout, property_id=args.property_id, schema=args.schema,
                            datadir=args.expected_datadir, run_id=args.run_id, candidate_sha=args.candidate_sha,
                            coverage_from=args.coverage_from, cutover_at=args.cutover_at)
    write_evidence(args.out, manifest)
    print("OBSERVATION_EXPORTED; NOT VERIFIED; NO ATTESTATION AUTHORIZED")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="action", required=True)
    e = sub.add_parser("export-property")
    for name in ("mysql", "user", "schema", "expected-datadir", "property-id",
                 "run-id", "candidate-sha", "coverage-from", "cutover-at", "out"):
        e.add_argument("--" + name, required=True)
    e.add_argument("--confirm-qa-read-only", action="store_true")
    c = sub.add_parser("check")
    c.add_argument("--property", required=True)
    c.add_argument("--rental", required=True)
    c.add_argument("--out", help="Optional new JSON evidence file under existing F: evidence tree")
    args = parser.parse_args(argv)
    try:
        if args.action == "export-property":
            export(args)
            return 0
        p, ph = load_manifest(args.property)
        r, rh = load_manifest(args.rental)
        result = check(p, r)
        result["inputSha256"] = {"property": ph, "rental": rh}
        if args.out:
            write_evidence(args.out, result)
        print(json.dumps(result, indent=2, sort_keys=True))
        return 0 if result["comparison"] == "MATCHED_OBSERVATIONS" else 2
    except (Invalid, OSError, subprocess.SubprocessError, TypeError, KeyError) as ex:
        print("BLOCKED; NO ATTESTATION AUTHORIZED:", str(ex) if isinstance(ex, Invalid) else type(ex).__name__,
              file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

