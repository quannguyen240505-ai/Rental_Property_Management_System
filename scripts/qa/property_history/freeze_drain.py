"""Offline freeze/drain evidence consistency review. Never proves a live fence."""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path

import manifest as m

SHA256 = re.compile(r"[0-9a-f]{64}\Z")
NAME = re.compile(r"[A-Za-z0-9_-]{1,80}\.[A-Za-z0-9]{1,8}\Z")
WRITER = re.compile(r"[A-Za-z0-9_-]{1,80}\Z")
PROPERTY_REQUIRED = {f"W{i:02d}" for i in range(1, 20)} | {f"B{i:02d}" for i in range(1, 8)}
RENTAL_REQUIRED = {f"H{i:02d}" for i in range(1, 16)} | {f"B{i:02d}" for i in range(1, 13)}
DESCRIPTOR_VERSION = 3
SERVICES = ("Property", "Rental")
COUNTERS = ("activeWriteTransactions", "writeCapableSessions", "unresolvedIntents",
            "inFlightJobs", "activeLeases", "unaccountedWriters",
            "inFlightHttpRequestsOrResponses", "pendingAckHandlers",
            "unresolvedSnapshotOrDeliveryWork")
MAX_ARTIFACTS = 256


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def read_artifact(root, name):
    m.need(isinstance(name, str) and NAME.fullmatch(name), "ARTIFACT_NAME")
    path = root / name
    m.need(not path.is_symlink() and path.resolve(strict=True).parent == root
           and path.is_file(), "ARTIFACT_PATH")
    with path.open("rb") as f:
        raw = f.read(m.MAX_BYTES + 1)
    m.need(0 < len(raw) <= m.MAX_BYTES, "ARTIFACT_SIZE")
    return raw


def fingerprint(doc):
    # Conservative: entire projection except the extraction instant. Array reorder
    # is treated as drift; require deterministic ordering across repeat exports.
    return digest(json.dumps({k: v for k, v in doc.items() if k != "extractedAt"},
                             sort_keys=True, separators=(",", ":"), allow_nan=False).encode())


def inspect(root, descriptor_name, *, trusted_anchors=None, checker_sha=None, archive_bytes=None, diagnostic=False):
    root = Path(root).resolve(strict=True)
    descriptor_raw = read_artifact(root, descriptor_name)
    d = m.decode(descriptor_raw)
    m.require(d, ("schemaVersion", "qaRunId", "propertyId", "candidateShas",
                  "coverageFrom", "cutoverAt", "fenceStartedAt", "artifacts",
                  "inventory", "phases"), "DESCRIPTOR_FIELDS")
    m.need(type(d["schemaVersion"]) is int and d["schemaVersion"] == (2 if diagnostic else DESCRIPTOR_VERSION), "VERSION")
    m.need(isinstance(d["qaRunId"], str) and m.RUN_ID.fullmatch(d["qaRunId"]), "RUN_ID")
    m.uuid(d["propertyId"], "PROPERTY_ID")
    start, cut, fence = (m.instant(d[k], k) for k in ("coverageFrom", "cutoverAt", "fenceStartedAt"))
    m.need(start <= cut and fence <= cut, "FENCE_TIME_ORDER")
    shas = d["candidateShas"]
    m.need(isinstance(shas, dict) and set(shas) == {*SERVICES, "Auth"}
           and all(isinstance(x, str) and m.SHA.fullmatch(x) for x in shas.values()), "CANDIDATES")

    files = d["artifacts"]
    m.need(isinstance(files, dict) and 0 < len(files) <= MAX_ARTIFACTS, "ARTIFACT_LIST")
    used = set()
    cache = {}
    if not diagnostic:
        m.need(isinstance(trusted_anchors,dict) and set(trusted_anchors)=={"before","after"} and len(set(trusted_anchors.values()))==2 and checker_sha and archive_bytes, "TRUSTED_PHASE_ANCHORS_REQUIRED")

    def artifact(name):
        m.need(isinstance(name, str) and name in files and name != descriptor_name, "ARTIFACT_MISSING")
        expected = files[name]
        m.need(isinstance(expected, str) and SHA256.fullmatch(expected), "ARTIFACT_HASH")
        if name not in cache:
            cache[name] = read_artifact(root, name)
        raw = cache[name]
        m.need(digest(raw) == expected, "ARTIFACT_HASH_MISMATCH")
        used.add(name)
        return raw

    def refs(values):
        m.need(isinstance(values, list) and 0 < len(values) <= MAX_ARTIFACTS
               and all(isinstance(x, str) for x in values), "EVIDENCE_REFS")
        m.need(len(set(values)) == len(values), "DUPLICATE_REF")
        for name in values:
            artifact(name)

    inv = d["inventory"]
    m.need(isinstance(inv, dict) and set(inv) == set(SERVICES), "INVENTORY_SERVICES")
    inventories = {}
    for service in SERVICES:
        entry = m.require(inv[service], ("writerIds", "reviewEvidence"), "INVENTORY_FIELDS")
        ids = entry["writerIds"]
        m.need(isinstance(ids, list) and 0 < len(ids) <= 256
               and all(isinstance(x, str) and WRITER.fullmatch(x) for x in ids), "WRITER_IDS")
        m.need(len(set(ids)) == len(ids), "DUPLICATE_WRITER")
        if service == "Property":
            m.need(PROPERTY_REQUIRED <= set(ids), "PROPERTY_INVENTORY_INCOMPLETE")
        else:
            m.need(RENTAL_REQUIRED <= set(ids), "RENTAL_INVENTORY_INCOMPLETE")
        inventories[service] = set(ids)
        refs(entry["reviewEvidence"])

    phases = d["phases"]
    m.need(isinstance(phases, dict) and set(phases) == {"before", "after"}, "PHASES")
    observations = {}
    phase_evidence = {}
    reconciliation_refs = {}
    for phase in ("before", "after"):
        phase_doc = phases[phase]
        m.exact(phase_doc, ("observedAt", "services") if diagnostic else ("observedAt", "services", "binding"), "PHASE_FIELDS")
        when = m.instant(phase_doc["observedAt"], "OBSERVED_AT")
        services = phase_doc["services"]
        m.need(isinstance(services, dict) and set(services) == set(SERVICES), "PHASE_SERVICES")
        for service in SERVICES:
            record = m.require(services[service], ("writerObservations", "drainCounters",
                               "drainEvidence", "manifest"), "SERVICE_PHASE_FIELDS")
            writers = record["writerObservations"]
            m.need(isinstance(writers, dict) and set(writers) == inventories[service], "WRITER_COVERAGE")
            for writer in writers.values():
                m.require(writer, ("outcome", "evidence"), "WRITER_OBSERVATION")
                m.need(writer["outcome"] == "BLOCKED_OR_ISOLATED", "WRITER_NOT_FENCED")
                refs(writer["evidence"])
            counters = record["drainCounters"]
            m.need(isinstance(counters, dict) and set(counters) == set(COUNTERS)
                   and all(type(x) is int and x == 0 for x in counters.values()), "DRAIN_NOT_ZERO_OR_UNKNOWN")
            refs(record["drainEvidence"])
            phase_evidence[phase, service] = set(record["drainEvidence"])
            raw = artifact(record["manifest"])
            doc = m.decode(raw)
            m.metadata(doc, service)
            m.need(doc["qaRunId"] == d["qaRunId"] and doc["propertyId"] == d["propertyId"]
                   and doc["candidateSha"] == shas[service]
                   and m.instant(doc["coverageFrom"]) == start
                   and m.instant(doc["cutoverAt"]) == cut, "MANIFEST_BINDING")
            extracted = m.instant(doc["extractedAt"])
            # Before observation precedes cutover; after observation follows re-export.
            m.need(extracted >= cut, "EXPORT_BEFORE_CUTOVER")
            observations[phase, service] = (when, extracted, doc)
        p = observations[phase, "Property"][2]
        r = observations[phase, "Rental"][2]
        if diagnostic:
            m.need(m.check(p, r)["comparison"] == "MATCHED_OBSERVATIONS", "RECONCILIATION_MISMATCH")
        else:
            pp,rr,binding,_ = m.validate_reconciliation_bundle(artifact,phase_doc["binding"],trusted_anchors[phase],checker_sha,archive_bytes,dict(action="FREEZE_DRAIN",descriptorVersion=3,phase=phase,qaRunId=d["qaRunId"],propertyId=d["propertyId"],coverageFrom=d["coverageFrom"],cutoverAt=d["cutoverAt"],sourceCandidates={s:shas[s] for s in SERVICES}))
            m.need(binding["propertyObservation"]["name"]==services["Property"]["manifest"] and binding["rentalProjection"]["name"]==services["Rental"]["manifest"] and pp==p and rr==r,"PHASE_MANIFEST_BINDING")
            reconciliation_refs[phase]={phase_doc["binding"],*[binding[k]["name"] for k in ("raw","reviewAnchor","propertyObservation","rentalProjection")]}
            if phase=="after":m.need(reconciliation_refs["before"].isdisjoint(reconciliation_refs["after"]),"PHASE_ARTIFACT_REUSED")

    before = m.instant(phases["before"]["observedAt"])
    after = m.instant(phases["after"]["observedAt"])
    m.need(fence <= before <= cut < after, "PHASE_TIME_ORDER")
    for service in SERVICES:
        m.need(phase_evidence["before", service].isdisjoint(phase_evidence["after", service]),
               "DRAIN_EVIDENCE_REUSED")
        _, first, first_doc = observations["before", service]
        _, last, last_doc = observations["after", service]
        m.need(cut <= first < last <= after, "EXTRACTION_TIME_ORDER")
        m.need(fingerprint(first_doc) == fingerprint(last_doc), "MANIFEST_DRIFT")
    m.need(max(observations["before", s][1] for s in SERVICES)
           < min(observations["after", s][1] for s in SERVICES), "RECHECK_WINDOW_OVERLAP")
    m.need(used == set(files), "UNREFERENCED_ARTIFACT")
    return {
        "mode": "OFFLINE_EVIDENCE_CONSISTENCY_ONLY",
        "result": "DIAGNOSTIC_CONSISTENT_OBSERVATIONS" if diagnostic else "CONSISTENT_OBSERVATIONS",
        "runtimeFence": "NOT_VERIFIED", "drain": "NOT_VERIFIED",
        "attestation": "NOT_AUTHORIZED", "liveE2E": "NOT_AUTHORIZED",
        "descriptorSha256": digest(descriptor_raw),
        "checkedArtifacts": len(used),
        "writerCounts": {s: len(inventories[s]) for s in SERVICES},
        "mandatoryUnverified": ["artifact_authenticity", "all_deployed_writer_inventory",
                                "continuous_fence_and_drain", "no_transient_or_omitted_writes",
                                "snapshot_provenance_and_membership_completeness",
                                "inflight_transport_ack_and_delivery_disposition",
                                "actual_auth_scope_and_integrated_ci", "operator_and_team_approval"],
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bundle", required=True, help="Existing evidence directory; read only")
    parser.add_argument("--descriptor", required=True, help="JSON filename within bundle")
    parser.add_argument("--diagnostic",action="store_true")
    parser.add_argument("--before-anchor-sha256")
    parser.add_argument("--after-anchor-sha256")
    parser.add_argument("--checker-candidate")
    parser.add_argument("--review-archive")
    args = parser.parse_args(argv)
    try:
        print(json.dumps(inspect(args.bundle,args.descriptor,diagnostic=args.diagnostic,
            trusted_anchors={"before":args.before_anchor_sha256,"after":args.after_anchor_sha256},checker_sha=args.checker_candidate,archive_bytes=m.bounded_read(args.review_archive) if args.review_archive else None),indent=2,sort_keys=True))
        return 0
    except (m.Invalid, OSError, TypeError, KeyError, ValueError, RecursionError) as ex:
        print(json.dumps({"result": "BLOCKED", "runtimeFence": "NOT_VERIFIED",
                          "attestation": "NOT_AUTHORIZED",
                          "finding": str(ex) if isinstance(ex, m.Invalid) else type(ex).__name__}),
              file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
