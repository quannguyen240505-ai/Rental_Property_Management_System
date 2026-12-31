"""Offline attestation transition observation checker; no database or mutation."""
from __future__ import annotations

import argparse
import json
import sys

import manifest as m
from freeze_drain import SHA256, fingerprint

COVERAGE_FIELDS = {"propertyId", "coverageFrom", "cutoverAt", "reconciledAt", "attestationId", "state"}


def coverage(row, prop, state):
    m.need(isinstance(row, dict) and set(row) == COVERAGE_FIELDS, "COVERAGE_FIELDS")
    m.need(m.uuid(row["propertyId"]) == prop["propertyId"], "COVERAGE_PROPERTY")
    m.uuid(row["attestationId"], "ATTESTATION_ID")
    m.need(row["state"] == state, "COVERAGE_STATE")
    start, cut, reconciled = (m.instant(row[k], k) for k in
                              ("coverageFrom", "cutoverAt", "reconciledAt"))
    m.need(start == m.instant(prop["coverageFrom"]) and cut == m.instant(prop["cutoverAt"])
           and start <= cut <= reconciled, "COVERAGE_BOUNDARY")
    return reconciled


def property_snapshot(doc):
    m.metadata(doc, "Property")
    m.need(doc.get("propertyExists") is True, "PROPERTY_NOT_FOUND")
    target = m.require(doc.get("qaTarget"), ("port", "schema", "datadir"), "QA_TARGET")
    m.need(type(target["port"]) is int and target["port"] == m.QA_PORT
           and isinstance(target["schema"], str) and m.QA_SCHEMA.fullmatch(target["schema"]), "QA_TARGET")
    m.canonical_dir(target["datadir"])
    for field in ("currentRooms", "occupancies", "operations", "coverageRows"):
        m.need(len(m.rows(doc, field)) <= m.MAX_ROWS, "ROW_LIMIT_EXCEEDED")


def history_fingerprint(doc):
    # Exact full manifest other than extraction time and the *separately*
    # validated coverage transition. Never suppress any ledger fields.
    return fingerprint({k: v for k, v in doc.items() if k != "coverageRows"})


def _check_transition(expected, snapshots):
    """snapshots maps role to (loaded JSON, SHA256 of original bytes).
    This checks observations, not provenance or commit authorization.
    """
    keys = {"schemaVersion", "action", "qaRunId", "propertyId", "attemptedAt",
            "expectedCoverage", "beforeSha256"}
    m.need(isinstance(expected, dict) and set(expected) == keys
           and type(expected["schemaVersion"]) is int and expected["schemaVersion"] == 1, "EXPECTED_FIELDS")
    action = expected["action"]
    m.need(action in ("FIRST_PROVISION", "REVOKE"), "ACTION")
    roles = {"propertyBefore", "propertyAfter"}
    if action == "FIRST_PROVISION":
        roles |= {"rentalBefore", "rentalAfter"}
    m.need(set(snapshots) == roles, "SNAPSHOT_ROLES")
    before_roles = {k for k in roles if k.endswith("Before")}
    bindings = expected["beforeSha256"]
    m.need(isinstance(bindings, dict) and set(bindings) == before_roles, "BEFORE_BINDINGS")
    for role, (doc, raw_hash) in snapshots.items():
        m.need(isinstance(raw_hash, str) and SHA256.fullmatch(raw_hash), "SNAPSHOT_HASH")
        if role in before_roles:
            m.need(bindings[role] == raw_hash, "BEFORE_HASH_MISMATCH")
        m.need(isinstance(doc, dict) and doc.get("qaRunId") == expected["qaRunId"]
               and doc.get("propertyId") == expected["propertyId"], "RUN_PROPERTY_BINDING")

    p0, p1 = (snapshots[k][0] for k in ("propertyBefore", "propertyAfter"))
    property_snapshot(p0)
    property_snapshot(p1)
    attempted = m.instant(expected["attemptedAt"], "ATTEMPTED_AT")
    times = {k: m.instant(doc["extractedAt"], "EXTRACTED_AT") for k, (doc, _) in snapshots.items()}
    m.need(max(times[k] for k in before_roles) <= attempted <=
           min(times[k] for k in roles - before_roles), "ATTEMPT_TIME_ORDER")
    m.need(max(times[k] for k in before_roles) < min(times[k] for k in roles - before_roles),
           "NO_INDEPENDENT_RECHECK_TIME")
    desired = expected["expectedCoverage"]
    reconciled = coverage(desired, p1, "VERIFIED" if action == "FIRST_PROVISION" else "REVOKED")
    m.need(reconciled <= attempted, "RECONCILED_AFTER_ATTEMPT")
    m.need(p1["coverageRows"] == [desired], "EXPECTED_COVERAGE_MISMATCH")
    m.need(history_fingerprint(p0) == history_fingerprint(p1), "PROPERTY_PROJECTION_DRIFT")

    if action == "FIRST_PROVISION":
        m.need(p0["coverageRows"] == [], "FIRST_COVERAGE_ALREADY_EXISTS")
        r0, r1 = (snapshots[k][0] for k in ("rentalBefore", "rentalAfter"))
        m.need(max(times[k] for k in before_roles) <= reconciled, "RECONCILED_BEFORE_EXPORT")
        # Do not pass an existing coverage row into the first-provision checker.
        # Only after exact transition verification, compare business projection.
        m.need(m.check(p0, r0)["comparison"] == "MATCHED_OBSERVATIONS", "INITIAL_RECONCILIATION")
        m.need(m.check(dict(p1, coverageRows=[]), r1)["comparison"] == "MATCHED_OBSERVATIONS",
               "FINAL_RECONCILIATION")
        m.need(fingerprint(r0) == fingerprint(r1), "RENTAL_PROJECTION_DRIFT")
    else:
        # Revocation is a safety action: existing business inconsistencies are
        # not a reason to require successful reconciliation before revocation.
        # This checker only observes whether the exact row changed state.
        previous = dict(desired, state="VERIFIED")
        coverage(previous, p0, "VERIFIED")
        m.need(reconciled <= times["propertyBefore"], "COVERAGE_NEWER_THAN_BEFORE")
        m.need(p0["coverageRows"] == [previous], "REVOKE_PRIOR_ROW_MISMATCH")

    return dict(mode="OFFLINE_TRANSITION_OBSERVATION_ONLY",
                result="EXPECTED_TRANSITION_OBSERVED",
                action=action, attestation="NOT_AUTHORIZED", runtimeFence="NOT_VERIFIED",
                commitProvenance="NOT_VERIFIED", deliverySafety="NOT_VERIFIED",
                inputSha256={k: h for k, (_, h) in sorted(snapshots.items())},
                mandatoryUnverified=["artifact_authenticity", "snapshot_completeness",
                                     "approval_and_operator_identity", "commit_and_journal_provenance",
                                     "continuous_fence_no_transient_writes", "downstream_delivery_and_resume"])


def check_transition(expected, snapshots, *, diagnostic=False):
    """Legacy normalized comparison may diagnose, never accept FIRST_PROVISION."""
    m.need(isinstance(expected, dict), "EXPECTED_FIELDS")
    m.need(expected.get("action") == "REVOKE" or diagnostic, "PROVENANCE_REQUIRED")
    result=_check_transition(expected,snapshots)
    if expected.get("action")=="FIRST_PROVISION":
        result["result"]="DIAGNOSTIC_EXPECTED_TRANSITION_OBSERVED"
        result["mode"]="LEGACY_DIAGNOSTIC_ONLY"
    return result


def inspect_first_provision(read,expected_name,receipt_name,expected_sha,receipt_sha,
                            before_anchor,after_anchor,checker_sha,archive_bytes):
    """Offline observation with independently pinned before intent and after seal."""
    m.need(all(isinstance(x,str) and SHA256.fullmatch(x) for x in (expected_sha,receipt_sha,before_anchor,after_anchor)) and before_anchor!=after_anchor,"INDEPENDENT_PINS_REQUIRED")
    expected=m.decode(m.bound_bytes(read,dict(name=expected_name,sha256=expected_sha),"EXPECTED_DESCRIPTOR_DIGEST"))
    m.exact(expected,("schemaVersion","action","qaRunId","propertyId","attemptedAt","expectedCoverage","beforeSha256","beforeBinding"),"EXPECTED_FIELDS")
    m.need(type(expected["schemaVersion"]) is int and expected["schemaVersion"]==2 and expected["action"]=="FIRST_PROVISION","EXPECTED_VERSION")
    receipt=m.decode(m.bound_bytes(read,dict(name=receipt_name,sha256=receipt_sha),"AFTER_RECEIPT_DIGEST"))
    m.exact(receipt,("schemaVersion","action","expectedDescriptorSha256","afterBinding","afterSha256"),"AFTER_RECEIPT_FIELDS")
    m.need(type(receipt["schemaVersion"]) is int and receipt["schemaVersion"]==1 and receipt["action"]=="FIRST_PROVISION_AFTER_RECEIPT" and receipt["expectedDescriptorSha256"]==expected_sha,"AFTER_RECEIPT_BINDING")
    m.exact(expected["beforeSha256"],("propertyBefore","rentalBefore"),"BEFORE_BINDINGS")
    m.exact(receipt["afterSha256"],("propertyAfter","rentalAfter"),"AFTER_BINDINGS")
    common=dict(action="FIRST_PROVISION",descriptorVersion=2,qaRunId=expected["qaRunId"],propertyId=expected["propertyId"],coverageFrom=expected["expectedCoverage"]["coverageFrom"],cutoverAt=expected["expectedCoverage"]["cutoverAt"])
    results={};snapshots={};names=set((expected_name,receipt_name))
    for phase,ref,anchor,hashes in (("before",expected["beforeBinding"],before_anchor,expected["beforeSha256"]),("after",receipt["afterBinding"],after_anchor,receipt["afterSha256"])):
        m.bound_bytes(read,ref,"PHASE_BINDING_DIGEST")
        prop,rental,binding,_=m.validate_reconciliation_bundle(read,ref["name"],anchor,checker_sha,archive_bytes,dict(common,phase=phase),expected_coverage=expected["expectedCoverage"] if phase=="after" else None)
        current={ref["name"],*[binding[k]["name"] for k in ("reviewAnchor","raw","propertyObservation","rentalProjection")]}
        m.need(names.isdisjoint(current),"PHASE_ARTIFACT_REUSED");names.update(current)
        suffix=phase.title()
        for service,doc,role in (("property",prop,"propertyObservation"),("rental",rental,"rentalProjection")):
            h=binding[role]["sha256"]
            m.need(hashes[service+suffix]==h,"PHASE_SNAPSHOT_DIGEST")
            snapshots[service+suffix]=(doc,h)
        results[phase]=binding["context"]
    ignore={"phase","serviceSnapshots","rawProfile"}
    m.need({k:v for k,v in results["before"].items() if k not in ignore}=={k:v for k,v in results["after"].items() if k not in ignore},"AFTER_CONTEXT_MISMATCH")
    # Reuse the established observed-transition checks after both original
    # snapshots (including the after coverage row) passed provenance validation.
    legacy={k:v for k,v in expected.items() if k!="beforeBinding"};legacy["schemaVersion"]=1
    out=_check_transition(legacy,snapshots)
    out.update(expectedSha256=expected_sha,afterReceiptSha256=receipt_sha,mode="OFFLINE_SYNTHETIC_BOUND_TRANSITION")
    return out


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--expected", required=True)
    parser.add_argument("--property-before")
    parser.add_argument("--property-after")
    parser.add_argument("--rental-before")
    parser.add_argument("--rental-after")
    parser.add_argument("--diagnostic",action="store_true")
    parser.add_argument("--bundle")
    parser.add_argument("--after-receipt")
    parser.add_argument("--expected-sha256")
    parser.add_argument("--after-receipt-sha256")
    parser.add_argument("--before-anchor-sha256")
    parser.add_argument("--after-anchor-sha256")
    parser.add_argument("--checker-candidate")
    parser.add_argument("--review-archive")
    args = parser.parse_args(argv)
    try:
        if args.bundle:
            m.need(not args.diagnostic and not any((args.property_before,args.property_after,args.rental_before,args.rental_after)) and args.review_archive,"BOUND_TRANSITION_ARGUMENTS")
            result=inspect_first_provision(m.artifact_reader(args.bundle),args.expected,args.after_receipt,args.expected_sha256,args.after_receipt_sha256,args.before_anchor_sha256,args.after_anchor_sha256,args.checker_candidate,m.bounded_read(args.review_archive))
            print(json.dumps(result,indent=2,sort_keys=True));return 0
        expected, expected_hash = m.load_manifest(args.expected)
        snapshots = {}
        for role, arg in (("propertyBefore", args.property_before), ("propertyAfter", args.property_after),
                          ("rentalBefore", args.rental_before), ("rentalAfter", args.rental_after)):
            if arg is not None:
                snapshots[role] = m.load_manifest(arg)
        result = check_transition(expected, snapshots,diagnostic=args.diagnostic)
        result["expectedSha256"] = expected_hash
        print(json.dumps(result, indent=2, sort_keys=True))
        return 0
    except (m.Invalid, OSError, TypeError, KeyError, ValueError, RecursionError) as ex:
        print(json.dumps(dict(result="BLOCKED", attestation="NOT_AUTHORIZED",
                              runtimeFence="NOT_VERIFIED",
                              finding=str(ex) if isinstance(ex, m.Invalid) else type(ex).__name__)),
              file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
