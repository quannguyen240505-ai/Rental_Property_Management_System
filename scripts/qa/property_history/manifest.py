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
        return json.loads(raw.decode("utf-8") if isinstance(raw, bytes) else raw, object_pairs_hook=unique_fields, parse_constant=reject_constant)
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


# Synthetic provenance validation. No production exporter or authorization.
MAPPING_VERSION = "rental-v14-projection-review-v1"
ARTIFACT_NAME = re.compile(r"[A-Za-z0-9_-]{1,80}\.[A-Za-z0-9]{1,8}\Z")
HEX_DIGEST = re.compile(r"[0-9a-f]{64}\Z")
ARCHIVE_SHA = "7b56c256b7854189662588445ec76cc5fb59d93af7bab7de72efe15a660de6c7"


def canonical_bytes(value):
    return (json.dumps(value, sort_keys=True, separators=(",", ":"),
                       ensure_ascii=False, allow_nan=False) + "\n").encode("utf-8")


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def exact(obj, keys, code):
    need(isinstance(obj, dict) and set(obj) == set(keys), code)
    return obj


def bounded_read(path):
    path = Path(path)
    need(not path.is_symlink() and path.is_file(), "ARTIFACT_PATH")
    with path.open("rb") as stream:
        data = stream.read(MAX_BYTES + 1)
    need(0 < len(data) <= MAX_BYTES, "ARTIFACT_SIZE")
    return data


def artifact_reader(root):
    root = Path(root).resolve(strict=True)
    cache = {}
    def read(name):
        need(isinstance(name, str) and ARTIFACT_NAME.fullmatch(name), "ARTIFACT_NAME")
        if name not in cache:
            path = root / name
            need(path.resolve(strict=True).parent == root, "ARTIFACT_PATH")
            cache[name] = bounded_read(path)
        return cache[name]
    return read


def bound_bytes(read, ref, code):
    exact(ref, ("name", "sha256"), "ARTIFACT_REF")
    need(isinstance(ref["sha256"], str) and HEX_DIGEST.fullmatch(ref["sha256"]), code)
    data = read(ref["name"])
    need(sha256(data) == ref["sha256"], code)
    return data


def schema_matches(value, rule):
    """Exact subset of JSON Schema used by the pinned v1 proposal.

    Only this vetted schema is interpreted; never execute caller schemas.
    Integer token types are deliberately stricter than JSON Schema numeric equality.
    """
    if "$ref" in rule:
        return schema_matches(value, PROVENANCE_DEFS[rule["$ref"].split("/")[-1]])
    if "const" in rule and (type(value) is not type(rule["const"]) or value != rule["const"]):
        return False
    if "enum" in rule and not any(type(value) is type(x) and value == x for x in rule["enum"]):
        return False
    types = {"object": dict, "array": list, "string": str, "integer": int,
             "null": type(None), "boolean": bool}
    if "type" in rule and type(value) is not types[rule["type"]]:
        return False
    if "anyOf" in rule and not any(schema_matches(value, x) for x in rule["anyOf"]):
        return False
    if "allOf" in rule and not all(schema_matches(value, x) for x in rule["allOf"]):
        return False
    if "if" in rule and schema_matches(value, rule["if"]) and not schema_matches(value, rule["then"]):
        return False
    if isinstance(value, dict):
        properties = rule.get("properties", {})
        if not set(rule.get("required", ())) <= value.keys():
            return False
        if rule.get("additionalProperties") is False and not value.keys() <= properties.keys():
            return False
        if any(not schema_matches(value[k], r) for k, r in properties.items() if k in value):
            return False
    if isinstance(value, list):
        if not rule.get("minItems", 0) <= len(value) <= rule.get("maxItems", MAX_ROWS):
            return False
        if rule.get("uniqueItems") and len({canonical_bytes(x) for x in value}) != len(value):
            return False
        if "items" in rule and not all(schema_matches(x, rule["items"]) for x in value):
            return False
    if isinstance(value, str):
        if len(value) > rule.get("maxLength", MAX_BYTES):
            return False
        if "pattern" in rule and not re.fullmatch(rule["pattern"], value):
            return False
    if type(value) is int and not rule.get("minimum", value) <= value <= rule.get("maximum", value):
        return False
    return True


def sql_utc(value):
    if value is None:
        return None
    need(isinstance(value, str), "RAW_TIMESTAMP")
    try:
        d = datetime.strptime(value, "%Y-%m-%d %H:%M:%S.%f")
    except ValueError:
        raise Invalid("RAW_TIMESTAMP") from None
    need(d.isoformat(sep=" ", timespec="microseconds") == value, "RAW_TIMESTAMP")
    return d.isoformat(timespec="microseconds") + "Z"


def validate_raw(raw, context):
    exact(raw, ("metadata", "tables"), "RAW_ENVELOPE")
    meta = exact(raw["metadata"], ("candidateSha", "caseId", "coverageFrom", "cutoverAt",
        "mappingVersion", "propertyId", "qaRunId", "scopeEvidence", "serviceSnapshots",
        "synthetic", "wireEncoding"), "RAW_METADATA")
    need(meta["synthetic"] is True and meta["mappingVersion"] == MAPPING_VERSION, "RAW_VERSION")
    for key in ("caseId", "coverageFrom", "cutoverAt", "propertyId", "qaRunId", "serviceSnapshots"):
        need(meta[key] == context[key], "RAW_CONTEXT")
    need(context["sourceCandidates"] == dict.fromkeys(("Property", "Rental"), meta["candidateSha"]), "RAW_CANDIDATE")
    for when in (meta["coverageFrom"], meta["cutoverAt"], *meta["serviceSnapshots"].values()):
        instant(when)
    need(instant(meta["coverageFrom"]) <= instant(meta["cutoverAt"]) <= min(map(instant, meta["serviceSnapshots"].values())), "RAW_TIME_ORDER")
    exact(meta["wireEncoding"], ("BINARY(16)", "DATETIME(6)", "BOOLEAN/TINYINT(1)"), "RAW_ENCODING")
    scope = exact(meta["scopeEvidence"], ("independentPropertyUniverse", "independentRentalUniverse", "verifiedEmptyModel", "watermarks"), "RAW_SCOPE")
    need(type(scope["verifiedEmptyModel"]) is bool and all(v is None or isinstance(v,str) for k,v in scope.items() if k != "verifiedEmptyModel"), "RAW_SCOPE")
    tables = exact(raw["tables"], ("Property", "Rental"), "RAW_SERVICES")
    result = {}
    for service, group in tables.items():
        expected_tables = {key.split(".")[1] for key in RAW_FIELDS if key.startswith(service + ".")}
        exact(group, expected_tables, "RAW_TABLES")
        for table, records in group.items():
            need(isinstance(records, list) and len(records) <= MAX_ROWS, "RAW_ROWS")
            for i, record in enumerate(records):
                field_types = RAW_FIELDS[service + "." + table]
                exact(record, field_types, "RAW_FIELDS")
                for field, value in record.items():
                    need(type(value).__name__ in field_types[field], "RAW_FIELD_TYPE")
                    if value is None:
                        continue
                    if field == "id" or field.endswith("_id"):
                        uuid(value, "RAW_UUID")
                    elif field.endswith("_at"):
                        (sql_utc if service == "Rental" else instant)(value)
                    elif field.endswith("_date") and field != "used_room_on_checkout_date":
                        try:
                            need(datetime.strptime(value, "%Y-%m-%d").date().isoformat() == value, "RAW_DATE")
                        except ValueError:
                            raise Invalid("RAW_DATE") from None
                    elif field in ("version", "contract_version"):
                        need(value >= 0, "RAW_VERSION_FIELD")
                    elif field == "ack_payload":
                        spec = RAW_FIELDS[service + "." + table + ".ack_payload"]
                        exact(value, spec, "RAW_ACK_FIELDS")
                        for k,v in value.items():
                            need(type(v).__name__ in spec[k], "RAW_ACK_TYPE")
                            if k.endswith("Id"): uuid(v, "RAW_ACK_UUID")
                            elif k == "committedAt": instant(v)
                pk = ("operation_id" if "operation_id" in record and "id" not in record else
                      "occupancy_id" if table == "room_occupancy_history" else
                      "property_id" if table == "property_occupancy_coverage" else "id")
                result[f"/tables/{service}/{table}/{i}"] = (service, table, i, pk, record)
    need(len(result) <= MAX_ROWS, "RAW_ROW_LIMIT")
    coverage = tables["Property"]["property_occupancy_coverage"]
    need((context["rawProfile"] == "SYNTHETIC_RAW_V1" and not coverage) or
         (context["rawProfile"] == "SYNTHETIC_FIRST_AFTER_V1" and len(coverage) == 1 and
          context["action"] == "FIRST_PROVISION" and context["phase"] == "after"), "RAW_COVERAGE_PROFILE")
    return result


def derive_rental(raw):
    """Reconstruct normalized view from the raw census; no submitted pointer is used."""
    from collections import Counter, defaultdict
    meta, tables = raw["metadata"], raw["tables"]
    r, p = tables["Rental"], tables["Property"]
    findings, occupancy = defaultdict(set), []
    def mark(code, table, ordinal):
        findings[code].add(f"/tables/Rental/{table}/{ordinal}")
    def index(table, field):
        result = defaultdict(list)
        for ordinal, row in enumerate(r[table]):
            result[row[field]].append((ordinal, row))
        return result
    contracts = index("rental_contracts", "id")
    profiles = index("tenant_profiles", "id")
    names = ("checkout_settlements", "rental_property_release_intents")
    children = [index(n, "contract_id") for n in names]
    for name, groups, code in zip(names, children, ("ORPHAN_RENTAL_CHECKOUT", "ORPHAN_RENTAL_RELEASE")):
        for cid, entries in groups.items():
            if cid not in contracts:
                for i,_ in entries: mark(code, name, i)
    activation_table = "rental_property_activation_intents"
    activations = r[activation_table]
    contract_counts = Counter(a["contract_id"] for a in activations)
    op_counts = Counter(a["operation_id"] for a in activations)
    for i,a in enumerate(activations):
        cid = a["contract_id"]
        if contract_counts[cid] != 1 or op_counts[a["operation_id"]] != 1:
            mark("DUPLICATE_CONFLICTING_ACTIVATION", activation_table, i); continue
        if not contracts[cid]:
            mark("ORPHAN_RENTAL_ACTIVATION", activation_table, i); continue
        if a["status"] != "ACKNOWLEDGED":
            found = any(o["operation_type"] == "OCCUPY" and o["operation_id"] == a["operation_id"] for o in p["room_lifecycle_operations"])
            mark("OCCUPY_ACK_NOT_RECONCILED" if found else "UNKNOWN_OCCUPY_OUTCOME", activation_table, i); continue
        if len(contracts[cid]) != 1:
            mark("AMBIGUOUS_RENTAL_CHAIN", activation_table, i); continue
        c = contracts[cid][0][1]
        profile = profiles[c["tenant_profile_id"]]
        if len(profile) != 1 or (c["room_id"], profile[0][1]["user_id"], c["hold_id"]) != (a["room_id"], a["tenant_user_id"], a["hold_id"]):
            mark("UNRESOLVED_RENTAL_IDENTITY", activation_table, i); continue
        if any(len(g[cid]) > 1 for g in children):
            mark("AMBIGUOUS_RENTAL_CHAIN", activation_table, i); continue
        (ci,ch), (ri,rel) = [g[cid][0] if g[cid] else (None,None) for g in children]
        occupied = sql_utc(a["acknowledged_at"])
        handed = sql_utc(ch["handed_over_at"]) if ch else None
        released = sql_utc(rel["acknowledged_at"]) if rel else None
        if ch and handed is None: mark("LEGACY_HANDOVER_UNKNOWN", names[0], ci)
        if rel and rel["status"] == "AWAITING_OCCUPANCY_IDENTITY": mark("RELEASE_AWAITING_IDENTITY", names[1], ri)
        if handed and (handed < occupied or released and handed > released): mark("INVALID_TIME_ORDER", names[0], ci)
        occupancy.append(dict(propertyId=a["property_id"], roomId=a["room_id"], contractId=cid,
            occupancyId=a["occupancy_id"], tenantUserId=a["tenant_user_id"], holdId=a["hold_id"],
            contractStatus=c["status"], activationStatus=a["status"], occupyOperationId=a["operation_id"],
            occupiedAt=occupied, hasCheckout=ch is not None, handedOverAt=handed,
            releaseStatus=rel["status"] if rel else None, releaseOperationId=rel["operation_id"] if rel else None,
            releasedAt=released))
    if not occupancy and not any(r.values()) and not meta["scopeEvidence"]["verifiedEmptyModel"]:
        findings["UNPROVEN_EMPTY_MEMBERSHIP"].add("/metadata/scopeEvidence")
    view = {k:meta[k] for k in ("candidateSha","propertyId","qaRunId","coverageFrom","cutoverAt")}
    view.update(schemaVersion=1,service="Rental",observationOnly=True,extractedAt=meta["serviceSnapshots"]["Rental"],
        occupancies=sorted(occupancy,key=lambda o:tuple(o[k] for k in ("propertyId", "roomId", "contractId", "occupancyId"))),blockingFindings=sorted(findings))
    return view, {k:sorted(v) for k,v in sorted(findings.items())}


# Pinned proposal schema definitions and observed synthetic field inventory.
PROVENANCE_DEFS = {'sha256': {'type': 'string', 'pattern': '^[0-9a-f]{64}$', 'maxLength': 64},
 'gitSha': {'type': 'string', 'pattern': '^[0-9a-f]{40}$', 'maxLength': 40},
 'uuid': {'type': 'string',
          'pattern': '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$',
          'maxLength': 36},
 'utc': {'type': 'string',
         'pattern': '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{6}Z$',
         'maxLength': 27},
 'id': {'type': 'string', 'pattern': '^[A-Za-z0-9_-]{1,64}$', 'maxLength': 64},
 'name': {'type': 'string', 'pattern': '^[A-Za-z0-9_-]{1,80}\\.[A-Za-z0-9]{1,8}$', 'maxLength': 89},
 'code': {'type': 'string', 'pattern': '^[A-Z][A-Z0-9_]{0,79}$', 'maxLength': 80},
 'rawPointer': {'type': 'string',
                'pattern': '^/tables/(Property/(properties|rooms|room_holds|room_lifecycle_operations|room_occupancy_history|property_occupancy_coverage)|Rental/(tenant_profiles|rental_contracts|rental_property_activation_intents|checkout_settlements|rental_finance_completions|rental_finance_operations|rental_property_release_intents))/(0|[1-9][0-9]*)$',
                'maxLength': 160},
 'findingPointer': {'anyOf': [{'$ref': '#/$defs/rawPointer'}, {'const': '/metadata/scopeEvidence'}]},
 'artifact': {'type': 'object',
              'properties': {'name': {'$ref': '#/$defs/name'}, 'sha256': {'$ref': '#/$defs/sha256'}},
              'required': ['name', 'sha256'],
              'additionalProperties': False},
 'mapping': {'type': 'object',
             'properties': {'version': {'const': 'rental-v14-projection-review-v1'},
                            'csvSha256': {'const': 'fd9a5ad9d41aeb9647c469b6bd79cfe88a305b9841b32f6c4ec971ff38fdc341'},
                            'fieldInventorySha256': {'const': '1c6039e9a3cffabf4a158946bdc64d715d69e06b760e4ca843d4a980222a3e93'},
                            'transformationSpecSha256': {'const': 'ca88f571933bec482190ecd0e630170c1d735ebf833404c5cb99cec001562e87'}},
             'required': ['version', 'csvSha256', 'fieldInventorySha256', 'transformationSpecSha256'],
             'additionalProperties': False},
 'context': {'type': 'object',
             'properties': {'action': {'enum': ['CHECK', 'FREEZE_DRAIN', 'FIRST_PROVISION']},
                            'descriptorVersion': {'enum': [1, 2, 3]},
                            'phase': {'enum': ['single', 'before', 'after']},
                            'caseId': {'$ref': '#/$defs/id'},
                            'qaRunId': {'$ref': '#/$defs/id'},
                            'propertyId': {'$ref': '#/$defs/uuid'},
                            'coverageFrom': {'$ref': '#/$defs/utc'},
                            'cutoverAt': {'$ref': '#/$defs/utc'},
                            'sourceCandidates': {'type': 'object',
                                                 'properties': {'Property': {'$ref': '#/$defs/gitSha'},
                                                                'Rental': {'$ref': '#/$defs/gitSha'}},
                                                 'required': ['Property', 'Rental'],
                                                 'additionalProperties': False},
                            'checkerCandidateSha': {'$ref': '#/$defs/gitSha'},
                            'serviceSnapshots': {'type': 'object',
                                                 'properties': {'Property': {'$ref': '#/$defs/utc'},
                                                                'Rental': {'$ref': '#/$defs/utc'}},
                                                 'required': ['Property', 'Rental'],
                                                 'additionalProperties': False},
                            'rawProfile': {'enum': ['SYNTHETIC_RAW_V1', 'SYNTHETIC_FIRST_AFTER_V1']}},
             'required': ['action',
                          'descriptorVersion',
                          'phase',
                          'caseId',
                          'qaRunId',
                          'propertyId',
                          'coverageFrom',
                          'cutoverAt',
                          'sourceCandidates',
                          'checkerCandidateSha',
                          'serviceSnapshots',
                          'rawProfile'],
             'additionalProperties': False,
             'allOf': [{'if': {'properties': {'action': {'const': 'CHECK'}}},
                        'then': {'properties': {'descriptorVersion': {'const': 1},
                                                'phase': {'const': 'single'},
                                                'rawProfile': {'const': 'SYNTHETIC_RAW_V1'}}}},
                       {'if': {'properties': {'action': {'const': 'FREEZE_DRAIN'}}},
                        'then': {'properties': {'descriptorVersion': {'const': 3},
                                                'phase': {'enum': ['before', 'after']},
                                                'rawProfile': {'const': 'SYNTHETIC_RAW_V1'}}}},
                       {'if': {'properties': {'action': {'const': 'FIRST_PROVISION'},
                                              'phase': {'const': 'before'}}},
                        'then': {'properties': {'descriptorVersion': {'const': 2},
                                                'rawProfile': {'const': 'SYNTHETIC_RAW_V1'}}}},
                       {'if': {'properties': {'action': {'const': 'FIRST_PROVISION'},
                                              'phase': {'const': 'after'}}},
                        'then': {'properties': {'descriptorVersion': {'const': 2},
                                                'rawProfile': {'const': 'SYNTHETIC_FIRST_AFTER_V1'}}}},
                       {'if': {'properties': {'action': {'const': 'FIRST_PROVISION'}}},
                        'then': {'properties': {'phase': {'enum': ['before', 'after']}}}}]},
 'countTables': {'type': 'object',
                 'properties': {'Property': {'type': 'object',
                                             'properties': {'properties': {'type': 'integer',
                                                                           'minimum': 0,
                                                                           'maximum': 20000},
                                                            'rooms': {'type': 'integer',
                                                                      'minimum': 0,
                                                                      'maximum': 20000},
                                                            'room_holds': {'type': 'integer',
                                                                           'minimum': 0,
                                                                           'maximum': 20000},
                                                            'room_lifecycle_operations': {'type': 'integer',
                                                                                          'minimum': 0,
                                                                                          'maximum': 20000},
                                                            'room_occupancy_history': {'type': 'integer',
                                                                                       'minimum': 0,
                                                                                       'maximum': 20000},
                                                            'property_occupancy_coverage': {'type': 'integer',
                                                                                            'minimum': 0,
                                                                                            'maximum': 20000}},
                                             'required': ['properties',
                                                          'rooms',
                                                          'room_holds',
                                                          'room_lifecycle_operations',
                                                          'room_occupancy_history',
                                                          'property_occupancy_coverage'],
                                             'additionalProperties': False},
                                'Rental': {'type': 'object',
                                           'properties': {'tenant_profiles': {'type': 'integer',
                                                                              'minimum': 0,
                                                                              'maximum': 20000},
                                                          'rental_contracts': {'type': 'integer',
                                                                               'minimum': 0,
                                                                               'maximum': 20000},
                                                          'rental_property_activation_intents': {'type': 'integer',
                                                                                                 'minimum': 0,
                                                                                                 'maximum': 20000},
                                                          'checkout_settlements': {'type': 'integer',
                                                                                   'minimum': 0,
                                                                                   'maximum': 20000},
                                                          'rental_finance_completions': {'type': 'integer',
                                                                                         'minimum': 0,
                                                                                         'maximum': 20000},
                                                          'rental_finance_operations': {'type': 'integer',
                                                                                        'minimum': 0,
                                                                                        'maximum': 20000},
                                                          'rental_property_release_intents': {'type': 'integer',
                                                                                              'minimum': 0,
                                                                                              'maximum': 20000}},
                                           'required': ['tenant_profiles',
                                                        'rental_contracts',
                                                        'rental_property_activation_intents',
                                                        'checkout_settlements',
                                                        'rental_finance_completions',
                                                        'rental_finance_operations',
                                                        'rental_property_release_intents'],
                                           'additionalProperties': False}},
                 'required': ['Property', 'Rental'],
                 'additionalProperties': False},
 'scopeDecision': {'type': 'object',
                   'properties': {'recordPointer': {'$ref': '#/$defs/rawPointer'},
                                  'classification': {'enum': ['SCOPE_INPUT', 'OUTSIDE_COMPARISON', 'UNRESOLVED']},
                                  'reasonCode': {'$ref': '#/$defs/code'},
                                  'proofRefs': {'type': 'array',
                                                'items': {'$ref': '#/$defs/artifact'},
                                                'minItems': 0,
                                                'maxItems': 32}},
                   'required': ['recordPointer', 'classification', 'reasonCode', 'proofRefs'],
                   'additionalProperties': False},
 'scope': {'type': 'object',
           'properties': {'model': {'enum': ['SYNTHETIC_FIXTURE_SCOPE', 'SYNTHETIC_PROVEN_EMPTY', 'UNPROVEN']},
                          'metadataScopeSha256': {'$ref': '#/$defs/sha256'},
                          'proofRefs': {'type': 'array',
                                        'items': {'$ref': '#/$defs/artifact'},
                                        'minItems': 0,
                                        'maxItems': 32},
                          'decisions': {'type': 'array',
                                        'items': {'$ref': '#/$defs/scopeDecision'},
                                        'minItems': 0,
                                        'maxItems': 20000}},
           'required': ['model', 'metadataScopeSha256', 'proofRefs', 'decisions'],
           'additionalProperties': False},
 'sourceEvidence': {'type': 'object',
                    'properties': {'archiveSha256': {'const': '7b56c256b7854189662588445ec76cc5fb59d93af7bab7de72efe15a660de6c7'},
                                   'sourceMemberPath': {'type': 'string',
                                                        'pattern': '^fixtures/[0-9]{2}-[a-z0-9-]+/synthetic-raw\\.json$',
                                                        'maxLength': 160},
                                   'sourceMemberSha256': {'$ref': '#/$defs/sha256'},
                                   'derivative': {'anyOf': [{'type': 'object',
                                                             'properties': {'parentRawSha256': {'$ref': '#/$defs/sha256'},
                                                                            'recipeId': {'$ref': '#/$defs/id'}},
                                                             'required': ['parentRawSha256', 'recipeId'],
                                                             'additionalProperties': False},
                                                            {'type': 'null'}]}},
                    'required': ['archiveSha256', 'sourceMemberPath', 'sourceMemberSha256', 'derivative'],
                    'additionalProperties': False},
 'anchor': {'type': 'object',
            'properties': {'schemaVersion': {'const': 1},
                           'kind': {'const': 'BE60_REVIEW_ANCHOR'},
                           'synthetic': {'const': True},
                           'normalizedSchemaVersion': {'const': 1},
                           'context': {'$ref': '#/$defs/context'},
                           'mapping': {'$ref': '#/$defs/mapping'},
                           'raw': {'$ref': '#/$defs/artifact'},
                           'propertyObservation': {'$ref': '#/$defs/artifact'},
                           'scope': {'$ref': '#/$defs/scope'},
                           'sourceEvidence': {'$ref': '#/$defs/sourceEvidence'}},
            'required': ['schemaVersion',
                         'kind',
                         'synthetic',
                         'normalizedSchemaVersion',
                         'context',
                         'mapping',
                         'raw',
                         'propertyObservation',
                         'scope',
                         'sourceEvidence'],
            'additionalProperties': False},
 'link': {'type': 'object',
          'properties': {'view': {'enum': ['Property', 'Rental']},
                         'pointer': {'type': 'string',
                                     'pattern': '^/(occupancies|operations|currentRooms|coverageRows)/(0|[1-9][0-9]*)$',
                                     'maxLength': 96},
                         'relation': {'enum': ['OCCUPANCY',
                                               'OCCUPY_ACK',
                                               'RELEASE_ACK',
                                               'CURRENT_ROOM',
                                               'COVERAGE']},
                         'viaRawPointers': {'type': 'array',
                                            'items': {'$ref': '#/$defs/rawPointer'},
                                            'minItems': 0,
                                            'maxItems': 32,
                                            'uniqueItems': True}},
          'required': ['view', 'pointer', 'relation', 'viaRawPointers'],
          'additionalProperties': False},
 'trace': {'type': 'object',
           'properties': {'service': {'enum': ['Property', 'Rental']},
                          'table': {'enum': ['properties',
                                             'rooms',
                                             'room_holds',
                                             'room_lifecycle_operations',
                                             'room_occupancy_history',
                                             'property_occupancy_coverage',
                                             'tenant_profiles',
                                             'rental_contracts',
                                             'rental_property_activation_intents',
                                             'checkout_settlements',
                                             'rental_finance_completions',
                                             'rental_finance_operations',
                                             'rental_property_release_intents']},
                          'ordinal': {'type': 'integer', 'minimum': 0, 'maximum': 20000},
                          'recordPointer': {'$ref': '#/$defs/rawPointer'},
                          'primaryKeyColumn': {'enum': ['id', 'operation_id', 'occupancy_id', 'property_id']},
                          'primaryKey': {'$ref': '#/$defs/uuid'},
                          'rawRecordSha256': {'$ref': '#/$defs/sha256'},
                          'sourceDisposition': {'anyOf': [{'enum': ['AGREED', 'BLOCKED_RETAIN_RAW']},
                                                          {'type': 'null'}]},
                          'sourceRecordDisposition': {'anyOf': [{'enum': ['LINKED_RETAIN_RAW',
                                                                          'BLOCKED_RETAIN_RAW',
                                                                          'RETAIN_RAW_SCOPE_OR_UNRESOLVED']},
                                                                {'type': 'null'}]},
                          'recordDisposition': {'enum': ['LINKED_RETAIN_RAW',
                                                         'BLOCKED_RETAIN_RAW',
                                                         'SCOPE_INPUT_RETAIN_RAW',
                                                         'OUTSIDE_COMPARISON_RETAIN_RAW',
                                                         'UNRESOLVED_RETAIN_RAW']},
                          'reasonCode': {'$ref': '#/$defs/code'},
                          'links': {'type': 'array',
                                    'items': {'$ref': '#/$defs/link'},
                                    'minItems': 0,
                                    'maxItems': 32},
                          'recordFindings': {'type': 'array',
                                             'items': {'$ref': '#/$defs/code'},
                                             'minItems': 0,
                                             'maxItems': 128,
                                             'uniqueItems': True}},
           'required': ['service',
                        'table',
                        'ordinal',
                        'recordPointer',
                        'primaryKeyColumn',
                        'primaryKey',
                        'rawRecordSha256',
                        'sourceDisposition',
                        'sourceRecordDisposition',
                        'recordDisposition',
                        'reasonCode',
                        'links',
                        'recordFindings'],
           'additionalProperties': False,
           'allOf': [{'if': {'properties': {'recordDisposition': {'const': 'LINKED_RETAIN_RAW'}}},
                      'then': {'properties': {'links': {'minItems': 1}}}},
                     {'if': {'properties': {'recordDisposition': {'enum': ['UNRESOLVED_RETAIN_RAW',
                                                                           'BLOCKED_RETAIN_RAW']}}},
                      'then': {'properties': {'recordFindings': {'minItems': 1}}}}]},
 'finding': {'type': 'object',
             'properties': {'code': {'$ref': '#/$defs/code'},
                            'sourcePointers': {'type': 'array',
                                               'items': {'$ref': '#/$defs/findingPointer'},
                                               'minItems': 1,
                                               'maxItems': 20000,
                                               'uniqueItems': True}},
             'required': ['code', 'sourcePointers'],
             'additionalProperties': False},
 'binding': {'type': 'object',
             'properties': {'schemaVersion': {'const': 1},
                            'kind': {'const': 'BE60_PROVENANCE_BINDING'},
                            'synthetic': {'const': True},
                            'normalizedSchemaVersion': {'const': 1},
                            'context': {'$ref': '#/$defs/context'},
                            'mapping': {'$ref': '#/$defs/mapping'},
                            'reviewAnchor': {'$ref': '#/$defs/artifact'},
                            'raw': {'$ref': '#/$defs/artifact'},
                            'propertyObservation': {'$ref': '#/$defs/artifact'},
                            'rentalProjection': {'$ref': '#/$defs/artifact'},
                            'rentalFreezeFingerprint': {'$ref': '#/$defs/sha256'},
                            'counts': {'type': 'object',
                                       'properties': {'rawRecordCount': {'type': 'integer',
                                                                         'minimum': 0,
                                                                         'maximum': 20000},
                                                      'rawByTable': {'$ref': '#/$defs/countTables'},
                                                      'propertyOccupancyCount': {'type': 'integer',
                                                                                 'minimum': 0,
                                                                                 'maximum': 20000},
                                                      'propertyOperationCount': {'type': 'integer',
                                                                                 'minimum': 0,
                                                                                 'maximum': 20000},
                                                      'propertyCurrentRoomCount': {'type': 'integer',
                                                                                   'minimum': 0,
                                                                                   'maximum': 20000},
                                                      'propertyCoverageCount': {'type': 'integer',
                                                                                'minimum': 0,
                                                                                'maximum': 20000},
                                                      'projectionRowCount': {'type': 'integer',
                                                                             'minimum': 0,
                                                                             'maximum': 20000},
                                                      'traceRecordCount': {'type': 'integer',
                                                                           'minimum': 0,
                                                                           'maximum': 20000}},
                                       'required': ['rawRecordCount',
                                                    'rawByTable',
                                                    'propertyOccupancyCount',
                                                    'propertyOperationCount',
                                                    'propertyCurrentRoomCount',
                                                    'propertyCoverageCount',
                                                    'projectionRowCount',
                                                    'traceRecordCount'],
                                       'additionalProperties': False},
                            'recordTrace': {'type': 'array',
                                            'items': {'$ref': '#/$defs/trace'},
                                            'minItems': 0,
                                            'maxItems': 20000},
                            'findings': {'type': 'array',
                                         'items': {'$ref': '#/$defs/finding'},
                                         'minItems': 0,
                                         'maxItems': 128}},
             'required': ['schemaVersion',
                          'kind',
                          'synthetic',
                          'normalizedSchemaVersion',
                          'context',
                          'mapping',
                          'reviewAnchor',
                          'raw',
                          'propertyObservation',
                          'rentalProjection',
                          'rentalFreezeFingerprint',
                          'counts',
                          'recordTrace',
                          'findings'],
             'additionalProperties': False}}
RAW_FIELDS = {'Property.properties': {'id': ['str']},
 'Property.room_holds': {'customer_id': ['str'], 'id': ['str'], 'room_id': ['str'], 'status': ['str']},
 'Property.room_lifecycle_operations': {'applied_at': ['str'],
                                        'contract_id': ['str'],
                                        'hold_id': ['NoneType', 'str'],
                                        'occupancy_id': ['str'],
                                        'operation_id': ['str'],
                                        'operation_type': ['str'],
                                        'property_id': ['str'],
                                        'room_id': ['str'],
                                        'room_status': ['str'],
                                        'tenant_user_id': ['NoneType', 'str']},
 'Property.room_occupancy_history': {'contract_id': ['str'],
                                     'hold_id': ['NoneType', 'str'],
                                     'occupancy_id': ['str'],
                                     'occupied_at': ['str'],
                                     'property_id': ['str'],
                                     'released_at': ['NoneType', 'str'],
                                     'room_id': ['str'],
                                     'tenant_user_id': ['str']},
 'Property.rooms': {'id': ['str'], 'property_id': ['str'], 'status': ['str']},
 'Rental.checkout_settlements': {'checkout_date': ['str'],
                                 'contract_id': ['str'],
                                 'handed_over_at': ['NoneType', 'str'],
                                 'id': ['str'],
                                 'used_room_on_checkout_date': ['NoneType', 'bool']},
 'Rental.rental_contracts': {'end_date': ['str'],
                             'hold_id': ['NoneType', 'str'],
                             'id': ['str'],
                             'room_id': ['str'],
                             'start_date': ['str'],
                             'status': ['str'],
                             'tenant_profile_id': ['str'],
                             'version': ['int']},
 'Rental.rental_finance_completions': {'checkout_id': ['str'],
                                       'completed_at': ['str'],
                                       'contract_id': ['str'],
                                       'id': ['str'],
                                       'operation_id': ['str'],
                                       'settlement_id': ['str']},
 'Rental.rental_finance_operations': {'ack_id': ['str'],
                                      'ack_payload': ['dict'],
                                      'committed_at': ['str'],
                                      'contract_id': ['str'],
                                      'operation_id': ['str'],
                                      'operation_type': ['str'],
                                      'settlement_id': ['str']},
 'Rental.rental_finance_operations.ack_payload': {'ackId': ['str'],
                                                  'amount': ['NoneType'],
                                                  'committedAt': ['str'],
                                                  'contractId': ['str'],
                                                  'operationId': ['str'],
                                                  'settlementId': ['str'],
                                                  'status': ['str']},
 'Rental.rental_property_activation_intents': {'acknowledged_at': ['NoneType', 'str'],
                                               'contract_id': ['str'],
                                               'contract_version': ['int'],
                                               'created_at': ['str'],
                                               'hold_id': ['NoneType', 'str'],
                                               'occupancy_id': ['str'],
                                               'operation_id': ['str'],
                                               'property_id': ['str'],
                                               'room_id': ['str'],
                                               'status': ['str'],
                                               'tenant_user_id': ['str']},
 'Rental.rental_property_release_intents': {'acknowledged_at': ['NoneType', 'str'],
                                            'contract_id': ['str'],
                                            'created_at': ['str'],
                                            'finance_operation_id': ['str'],
                                            'occupancy_id': ['NoneType', 'str'],
                                            'operation_id': ['str'],
                                            'property_id': ['NoneType', 'str'],
                                            'room_id': ['str'],
                                            'status': ['str']},
 'Rental.tenant_profiles': {'id': ['str'], 'user_id': ['str']},
 'Property.property_occupancy_coverage': {'property_id': ['str'],
                                          'coverage_from': ['str'],
                                          'cutover_at': ['str'],
                                          'reconciled_at': ['str'],
                                          'attestation_id': ['str'],
                                          'state': ['str']}}


def fingerprint(doc):
    return sha256(json.dumps({k:v for k,v in doc.items() if k != "extractedAt"},
        sort_keys=True,separators=(",", ":"),allow_nan=False).encode())


def derive_property(raw, observed):
    """Rebuild the normalized Property business projection, retaining all raw rows."""
    meta, tables = raw["metadata"], raw["tables"]["Property"]
    prop = meta["propertyId"]
    need(tables["properties"] == [{"id":prop}], "RAW_PROPERTY_SCOPE")
    def camel(name):
        first,*rest=name.split("_");return first+"".join(s.title() for s in rest)
    def row_to_view(row):
        return {camel(k):v for k,v in row.items()}
    value={k:meta[k] for k in ("candidateSha","propertyId","qaRunId","coverageFrom","cutoverAt")}
    value.update(schemaVersion=1,service="Property",observationOnly=True,propertyExists=True,
        extractedAt=meta["serviceSnapshots"]["Property"],qaTarget=observed["qaTarget"],
        currentRooms=sorted([dict(roomId=x["id"],propertyId=x["property_id"],status=x["status"]) for x in tables["rooms"]],key=lambda x:x["roomId"]),
        occupancies=sorted(map(row_to_view,tables["room_occupancy_history"]),key=lambda x:x["occupancyId"]),
        operations=sorted(map(row_to_view,tables["room_lifecycle_operations"]),key=lambda x:x["operationId"]),
        coverageRows=list(map(row_to_view,tables["property_occupancy_coverage"])))
    # The Property output can use Java Instant's shortened representation; compare
    # timestamps as instants without changing the original byte digest.
    def normalize(doc):
        if isinstance(doc,dict):
            return {k:(instant(v).isoformat() if k in ("coverageFrom","cutoverAt","extractedAt","occupiedAt","releasedAt","appliedAt","reconciledAt") and v is not None else normalize(v)) for k,v in doc.items()}
        if isinstance(doc,list):return [normalize(x) for x in doc]
        return doc
    need(normalize(value)==normalize(observed), "PROPERTY_PROJECTION_MISMATCH")
    return value


def verify_archive(archive_bytes, anchor, raw_bytes):
    """Read only the exact, externally reviewed archive, never extract files."""
    import io, zipfile
    need(sha256(archive_bytes)==ARCHIVE_SHA,"REVIEW_ARCHIVE_DIGEST")
    source = anchor["sourceEvidence"]
    with zipfile.ZipFile(io.BytesIO(archive_bytes)) as archive:
        names=archive.namelist()
        need(len(names)==len(set(names)),"REVIEW_ARCHIVE_DUPLICATE")
        def read(name):
            info=archive.getinfo(name)
            need(info.file_size<=MAX_BYTES,"REVIEW_ARCHIVE_SIZE")
            return archive.read(info)
        mapping=anchor["mapping"]
        for key,name in (("csvSha256","RENTAL-MAPPING.csv"),("fieldInventorySha256","synthetic-field-inventory.json"),("transformationSpecSha256","TRANSFORMATION-SPEC.md")):
            need(sha256(read(name))==mapping[key],"MAPPING_PIN_MISMATCH")
        name=source["sourceMemberPath"]
        need(name==f"fixtures/{anchor['context']['caseId']}/synthetic-raw.json","SOURCE_CASE_BINDING")
        original=read(name)
        need(sha256(original)==source["sourceMemberSha256"],"SOURCE_MEMBER_DIGEST")
        if source["derivative"] is None:
            need(original==raw_bytes,"SOURCE_MEMBER_BYTES")
        else:
            need(source["derivative"]["parentRawSha256"]==sha256(original),"DERIVATIVE_PARENT_DIGEST")
        traces=decode(read("synthetic-record-trace.json"))[anchor["context"]["caseId"]]["records"]
        return {r["recordPointer"]:r for r in traces}


def verify_projection_binding(read, binding_name, trusted_anchor_sha, checker_sha,
                              archive_bytes, expected_context):
    """Shared staged validation through independent raw/projection checks.

    This function returns intermediate data only, and is not an acceptance API.
    Record disposition, complete cross-source join proof and phase receipts must
    also be checked before any MATCHED result is exposed.
    """
    need(isinstance(trusted_anchor_sha,str) and HEX_DIGEST.fullmatch(trusted_anchor_sha),"TRUSTED_ANCHOR_REQUIRED")
    need(isinstance(checker_sha,str) and SHA.fullmatch(checker_sha),"CHECKER_CANDIDATE_REQUIRED")
    binding=decode(read(binding_name))
    need(schema_matches(binding,PROVENANCE_DEFS["binding"]),"BINDING_SCHEMA")
    need(binding["reviewAnchor"]["sha256"]==trusted_anchor_sha,"TRUSTED_ANCHOR_MISMATCH")
    anchor=decode(bound_bytes(read,binding["reviewAnchor"],"TRUSTED_ANCHOR_MISMATCH"))
    need(schema_matches(anchor,PROVENANCE_DEFS["anchor"]),"ANCHOR_SCHEMA")
    # Compare raw digest before parsing, including mismatch between two refs.
    need(binding["raw"]==anchor["raw"],"RAW_SHA256_MISMATCH")
    raw_bytes=bound_bytes(read,binding["raw"],"RAW_SHA256_MISMATCH")
    for field in ("context","mapping","propertyObservation"):
        need(binding[field]==anchor[field],"ANCHOR_BINDING_MISMATCH")
    context=binding["context"]
    need(context["checkerCandidateSha"]==checker_sha and
         all(context.get(k)==v for k,v in expected_context.items()),"CONTEXT_BINDING_MISMATCH")
    names=[binding_name]+[binding[k]["name"] for k in ("reviewAnchor","raw","propertyObservation","rentalProjection")]
    need(len(names)==len(set(names)),"ARTIFACT_ROLE_COLLISION")
    source_trace=verify_archive(archive_bytes,anchor,raw_bytes)
    raw=decode(raw_bytes)
    occurrences=validate_raw(raw,context)
    p_bytes=bound_bytes(read,binding["propertyObservation"],"PROPERTY_SHA256_MISMATCH")
    rental_bytes=bound_bytes(read,binding["rentalProjection"],"PROJECTION_SHA256_MISMATCH")
    p,r=decode(p_bytes),decode(rental_bytes)
    metadata(p,"Property");metadata(r,"Rental")
    derive_property(raw,p)
    derived,findings=derive_rental(raw)
    # Raise a code-only diagnostic; never emit identities or raw pointers to stdout.
    submitted_findings=r.get("blockingFindings")
    need(isinstance(submitted_findings,list) and all(isinstance(x,str) for x in submitted_findings),"RENTAL_BLOCKING_FINDINGS")
    omitted=set(findings)-set(submitted_findings)
    if omitted:
        raise Invalid("ANOMALY_NOT_CARRIED_FORWARD:"+",".join(sorted(omitted)))
    need(rental_bytes==canonical_bytes(derived),"PROJECTION_MISMATCH")
    need(binding["rentalFreezeFingerprint"]==fingerprint(derived),"FINGERPRINT_MISMATCH")
    counts=dict(rawRecordCount=len(occurrences),traceRecordCount=len(occurrences),rawByTable={service:{table:len(rows) for table,rows in tables.items()} for service,tables in raw["tables"].items()},propertyOccupancyCount=len(p["occupancies"]),propertyOperationCount=len(p["operations"]),propertyCurrentRoomCount=len(p["currentRooms"]),propertyCoverageCount=len(p["coverageRows"]),projectionRowCount=len(r["occupancies"]))
    need(binding["counts"]==counts,"COUNTS_MISMATCH")
    need(anchor["scope"]["metadataScopeSha256"]==sha256(canonical_bytes(raw["metadata"]["scopeEvidence"])),"SCOPE_DIGEST_MISMATCH")
    expected_findings=[dict(code=k,sourcePointers=v) for k,v in findings.items()]
    need(binding["findings"]==expected_findings,"FINDING_TRACE_MISMATCH")
    traces=binding["recordTrace"]
    need(len(traces)==len(occurrences) and len({x["recordPointer"] for x in traces})==len(traces),"RAW_TRACE_MULTIPLICITY")
    need({x["recordPointer"] for x in traces}==occurrences.keys(),"RAW_TRACE_COMPLETENESS")
    for trace in traces:
        pointer=trace["recordPointer"]
        service,table,index,pk,row=occurrences[pointer]
        need((trace["service"],trace["table"],trace["ordinal"],trace["primaryKeyColumn"],trace["primaryKey"],trace["rawRecordSha256"])==(service,table,index,pk,row[pk],sha256(canonical_bytes(row))),"RAW_TRACE_IDENTITY")
        original=source_trace.get(pointer)
        if anchor["sourceEvidence"]["derivative"] is None:
            need(original is not None and (trace["sourceDisposition"],trace["sourceRecordDisposition"])==(original["disposition"],original["recordDisposition"]),"SOURCE_TRACE_LABEL_MISMATCH")
        elif original is None or original["rawRecordSha256"]!=trace["rawRecordSha256"]:
            need(trace["sourceDisposition"] is None and trace["sourceRecordDisposition"] is None,"DERIVATIVE_SOURCE_TRACE")
        else:
            need((trace["sourceDisposition"],trace["sourceRecordDisposition"])==(original["disposition"],original["recordDisposition"]),"SOURCE_TRACE_LABEL_MISMATCH")
        need(trace["recordFindings"]==sorted(code for code,refs in findings.items() if pointer in refs),"RECORD_FINDING_MISMATCH")
    return p,r,raw,anchor,binding,occurrences


def linked_candidates(raw, p, r, occurrences):
    """Compute candidate normalized targets through original tuple and chain fields.

    A link is never evidence on its own. Only links reconstructed from exact
    raw rows are acceptable. Distinct source ordinals are retained.
    """
    from collections import defaultdict
    by_table=defaultdict(list)
    for pointer,(service,table,_,_,row) in occurrences.items():
        by_table[table].append((pointer,row))
    def unique(table, **fields):
        matched=[(ptr,row) for ptr,row in by_table[table] if all(row.get(k)==v for k,v in fields.items())]
        need(len(matched)==1,"RAW_CHAIN_CARDINALITY")
        return matched[0]
    links=defaultdict(list)
    def add(ptr,view,pointer,relation,via=()):
        link=dict(view=view,pointer=pointer,relation=relation,viaRawPointers=sorted(set(via)))
        if link not in links[ptr]:links[ptr].append(link)
    for index,row in enumerate(p["currentRooms"]):
        ptr,_=unique("rooms",id=row["roomId"],property_id=row["propertyId"],status=row["status"])
        add(ptr,"Property",f"/currentRooms/{index}","CURRENT_ROOM")
    for index,row in enumerate(p["coverageRows"]):
        ptr,_=unique("property_occupancy_coverage",property_id=row["propertyId"],attestation_id=row["attestationId"],state=row["state"])
        add(ptr,"Property",f"/coverageRows/{index}","COVERAGE")
    identity_fields=dict(zip(("property_id","room_id","contract_id","occupancy_id","tenant_user_id","hold_id"),("propertyId","roomId","contractId","occupancyId","tenantUserId","holdId")))
    def identity(row):return {snake:row[camel] for snake,camel in identity_fields.items()}
    for index,row in enumerate(p["occupancies"]):
        ptr,_=unique("room_occupancy_history",**identity(row))
        add(ptr,"Property",f"/occupancies/{index}","OCCUPANCY")
    for index,row in enumerate(p["operations"]):
        ptr,_=unique("room_lifecycle_operations",operation_id=row["operationId"],operation_type=row["operationType"],**identity(row))
        add(ptr,"Property",f"/operations/{index}",row["operationType"]+"_ACK")
    for index,row in enumerate(r["occupancies"]):
        full=identity(row);target=f"/occupancies/{index}"
        ap,a=unique("rental_property_activation_intents",operation_id=row["occupyOperationId"],**full)
        cp,c=unique("rental_contracts",id=row["contractId"],room_id=row["roomId"],hold_id=row["holdId"])
        tp,t=unique("tenant_profiles",id=c["tenant_profile_id"],user_id=row["tenantUserId"])
        need(a["status"]=="ACKNOWLEDGED" and c["status"] in ("ACTIVE","ENDED") and 0<=a["contract_version"]<=c["version"],"ACTIVATION_VERSION_OR_STATE")
        # Rental SQL created_at and the Property JVM OCCUPY ACK are independent
        # clock observations, not a causal ordering proof. Validate both values;
        # the full operation identity and durable ledger/ACK below establish the link.
        instant(sql_utc(a["created_at"]), "ACTIVATION_CREATED_AT")
        instant(row["occupiedAt"])
        need(row["propertyId"]==raw["metadata"]["propertyId"],"RAW_PROPERTY_SCOPE")
        lp,l=unique("room_occupancy_history",**full)
        op,o=unique("room_lifecycle_operations",operation_id=row["occupyOperationId"],operation_type="OCCUPY",**full)
        need(instant(l["occupied_at"])==instant(o["applied_at"])==instant(row["occupiedAt"]) and o["room_status"]=="OCCUPIED","OCCUPY_ACK_MISMATCH")
        need((l["released_at"] is None and row["releasedAt"] is None) or (l["released_at"] is not None and row["releasedAt"] is not None and instant(l["released_at"])==instant(row["releasedAt"])),"LEDGER_RELEASE_MISMATCH")
        chain=[ap,cp,tp,lp,op]
        for ptr in chain:add(ptr,"Rental",target,"OCCUPANCY",[x for x in chain if x!=ptr])
        if row["holdId"] is not None:
            hp,h=unique("room_holds",id=row["holdId"],room_id=row["roomId"],customer_id=row["tenantUserId"],status="CONSUMED")
            add(hp,"Rental",target,"OCCUPANCY",chain)
        if row["hasCheckout"]:
            xp,x=unique("checkout_settlements",contract_id=row["contractId"])
            add(xp,"Rental",target,"OCCUPANCY",chain)
            need(sql_utc(x["handed_over_at"])==row["handedOverAt"],"HANDOVER_MISMATCH")
        if row["releasedAt"] is not None:
            need(row["hasCheckout"] and row["handedOverAt"] is not None and row["releaseStatus"]=="ACKNOWLEDGED","RELEASE_CHAIN_STATE")
            release_full={k:v for k,v in full.items() if k not in ("tenant_user_id","hold_id")}
            rp,release=unique("rental_property_release_intents",operation_id=row["releaseOperationId"],**release_full)
            pp,property_release=unique("room_lifecycle_operations",operation_id=row["releaseOperationId"],operation_type="RELEASE",tenant_user_id=None,hold_id=None,**release_full)
            fp,finance=unique("rental_finance_operations",operation_id=release["finance_operation_id"],contract_id=row["contractId"],operation_type="FINANCE_COMPLETION")
            ep,completion=unique("rental_finance_completions",operation_id=finance["operation_id"],contract_id=row["contractId"],checkout_id=x["id"],settlement_id=finance["settlement_id"])
            ack=finance["ack_payload"]
            need((ack["ackId"],ack["contractId"],ack["operationId"],ack["settlementId"],ack["status"])==(finance["ack_id"],row["contractId"],finance["operation_id"],finance["settlement_id"],"COMPLETED"),"FINANCE_ACK_IDENTITY")
            # Durable identity links above establish the observed causal chain.
            # JVM and SQL timestamps are separate clock observations, not commit ordering proof.
            # Keep strict timestamp parsing, without imposing cross-clock inequalities.
            need(release["status"]=="ACKNOWLEDGED","RELEASE_CHAIN_STATE")
            instant(ack["committedAt"])
            for value in (finance["committed_at"],completion["completed_at"],release["created_at"]):
                instant(sql_utc(value))
            released=instant(row["releasedAt"])
            need(instant(property_release["applied_at"])==instant(sql_utc(release["acknowledged_at"]))==released and property_release["room_status"]=="AVAILABLE","RELEASE_ACK_MISMATCH")
            for ptr in (rp,pp,fp,ep):add(ptr,"Rental",target,"OCCUPANCY",[*chain,xp,*[x for x in (rp,pp,fp,ep) if x!=ptr]])
    return links


def verify_disposition(read,p,r,raw,anchor,binding,occurrences):
    # Block anomalies before linking any ambiguous chain: no winner selection.
    need(not binding["findings"],"RENTAL_REPORTED_BLOCKERS:"+",".join(x["code"] for x in binding["findings"]))
    scope=anchor["scope"]
    need(scope["model"]!="UNPROVEN" and scope["proofRefs"],"UNPROVEN_SCOPE")
    for ref in scope["proofRefs"]:bound_bytes(read,ref,"SCOPE_PROOF_DIGEST")
    if not r["occupancies"]:
        proof=raw["metadata"]["scopeEvidence"]
        need(scope["model"]=="SYNTHETIC_PROVEN_EMPTY" and proof["verifiedEmptyModel"] is True and all(proof[k] for k in ("independentPropertyUniverse","independentRentalUniverse","watermarks")),"UNPROVEN_EMPTY_MEMBERSHIP")
    else:
        need(scope["model"]=="SYNTHETIC_FIXTURE_SCOPE","SCOPE_MODEL")
    decisions=scope["decisions"]
    by_pointer={x["recordPointer"]:x for x in decisions}
    need(len(by_pointer)==len(decisions) and by_pointer.keys()<=occurrences.keys(),"SCOPE_DECISION_MULTIPLICITY")
    # Duplicate physical identities are not resolved by a dictionary overwrite.
    keys=[(s,t,row[pk]) for s,t,_,pk,row in occurrences.values()]
    need(len(keys)==len(set(keys)),"DUPLICATE_RAW_PRIMARY_KEY")
    expected=linked_candidates(raw,p,r,occurrences)
    for trace in binding["recordTrace"]:
        pointer=trace["recordPointer"];service,table,_,_,row=occurrences[pointer]
        actual=trace["links"]
        wanted=expected.get(pointer,[])
        # The verified graph supplies all links and their exact via pointers;
        # link list order is immaterial; duplicate links are not allowed.
        need(sorted(map(canonical_bytes,actual))==sorted(map(canonical_bytes,wanted)),"TRACE_LINK_MISMATCH")
        decision=by_pointer.get(pointer)
        if trace["sourceRecordDisposition"]=="RETAIN_RAW_SCOPE_OR_UNRESOLVED" or not wanted:
            need(decision is not None and decision["proofRefs"],"UNRESOLVED_RAW_DISPOSITION")
            for ref in decision["proofRefs"]:bound_bytes(read,ref,"SCOPE_PROOF_DIGEST")
            # The only scope-only rows proven by this synthetic profile are
            # property/room census. No general unresolved->outside conversion.
            need(decision["classification"]=="SCOPE_INPUT" and service=="Property" and table in ("properties","rooms"),"UNRESOLVED_RAW_DISPOSITION")
            need(trace["recordDisposition"]=="SCOPE_INPUT_RETAIN_RAW" and trace["reasonCode"]==decision["reasonCode"],"RECORD_DISPOSITION_MISMATCH")
        else:
            need(decision is None and trace["recordDisposition"]=="LINKED_RETAIN_RAW" and trace["reasonCode"]=="FULL_TUPLE_LINKED","RECORD_DISPOSITION_MISMATCH")
    need(not any(x["classification"]!="SCOPE_INPUT" for x in decisions),"UNRESOLVED_SCOPE")


def validate_reconciliation_bundle(read,binding_name,trusted_anchor_sha,checker_sha,archive_bytes,expected_context, *, expected_coverage=None):
    p,r,raw,anchor,binding,occurrences=verify_projection_binding(read,binding_name,trusted_anchor_sha,checker_sha,archive_bytes,expected_context)
    verify_disposition(read,p,r,raw,anchor,binding,occurrences)
    business_property=p
    if binding["context"]["rawProfile"]=="SYNTHETIC_FIRST_AFTER_V1":
        exact(expected_coverage,("propertyId","coverageFrom","cutoverAt","reconciledAt","attestationId","state"),"EXPECTED_COVERAGE_REQUIRED")
        need(expected_coverage["state"]=="VERIFIED" and p["coverageRows"]==[expected_coverage] and expected_coverage["propertyId"]==p["propertyId"],"EXPECTED_COVERAGE_MISMATCH")
        uuid(expected_coverage["attestationId"],"ATTESTATION_ID")
        need(instant(expected_coverage["coverageFrom"])==instant(p["coverageFrom"]) and instant(expected_coverage["cutoverAt"])==instant(p["cutoverAt"])<=instant(expected_coverage["reconciledAt"])<=instant(p["extractedAt"]),"COVERAGE_BOUNDARY")
        business_property=dict(p,coverageRows=[])
    else:
        need(expected_coverage is None,"UNEXPECTED_COVERAGE_INTENT")
    result=check(business_property,r)
    need(result["comparison"]=="MATCHED_OBSERVATIONS","RECONCILIATION_MISMATCH")
    result["mode"]="OFFLINE_SYNTHETIC_PROVENANCE_CHECK"
    result["inputSha256"]={"property":binding["propertyObservation"]["sha256"],"rental":binding["rentalProjection"]["sha256"],"raw":binding["raw"]["sha256"],"reviewAnchor":trusted_anchor_sha}
    return p,r,binding,result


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
    c.add_argument("--property")
    c.add_argument("--rental")
    c.add_argument("--diagnostic", action="store_true", help="Legacy normalized comparison only; not acceptance")
    c.add_argument("--bundle")
    c.add_argument("--binding")
    c.add_argument("--anchor-sha256")
    c.add_argument("--checker-candidate")
    c.add_argument("--review-archive")
    c.add_argument("--out", help="Optional new JSON evidence file under existing F: evidence tree")
    args = parser.parse_args(argv)
    try:
        if args.action == "export-property":
            export(args)
            return 0
        if args.diagnostic:
            need(args.property and args.rental and not any((args.binding,args.bundle,args.anchor_sha256,args.checker_candidate,args.review_archive)), "DIAGNOSTIC_ARGUMENTS")
            p, ph = load_manifest(args.property)
            r, rh = load_manifest(args.rental)
            result = check(p, r)
            result["inputSha256"] = {"property": ph, "rental": rh}
            result["mode"] = "LEGACY_DIAGNOSTIC_ONLY"
            result["acceptance"] = "NOT_ACCEPTED"
            result["comparison"] = "DIAGNOSTIC_" + result["comparison"]
        else:
            need(all((args.bundle,args.binding,args.anchor_sha256,args.checker_candidate,args.review_archive)) and not args.property and not args.rental, "PROVENANCE_REQUIRED")
            _,_,_,result = validate_reconciliation_bundle(artifact_reader(args.bundle),args.binding,args.anchor_sha256,args.checker_candidate,bounded_read(args.review_archive),dict(action="CHECK",descriptorVersion=1,phase="single"))
        if args.out:
            write_evidence(args.out, result)
        print(json.dumps(result, indent=2, sort_keys=True))
        return 0 if result["comparison"] in ("MATCHED_OBSERVATIONS", "DIAGNOSTIC_MATCHED_OBSERVATIONS") else 2
    except (Invalid, OSError, subprocess.SubprocessError, TypeError, KeyError, ValueError, RecursionError) as ex:
        print("BLOCKED; NO ATTESTATION AUTHORIZED:", str(ex) if isinstance(ex, Invalid) else type(ex).__name__,
              file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

