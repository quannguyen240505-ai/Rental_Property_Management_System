"""Synthetic evidence bundle only; no processes, network, database or real identities."""
import copy
import json
import tempfile
import unittest
from pathlib import Path

import freeze_drain as f
import manifest as m
from test_manifest import fixture, P, FROM, CUT

BEFORE = "2026-01-02T23:59:00Z"
FENCE = "2026-01-02T23:50:00Z"
RECHECK = "2026-01-03T00:02:00Z"
AFTER = "2026-01-03T00:03:00Z"


class FreezeDryRun(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.p, self.r = fixture()
        self.d = dict(schemaVersion=2, qaRunId="qa-synthetic", propertyId=P,
                      candidateShas={"Property": "a"*40, "Rental": "b"*40, "Auth": "c"*40},
                      coverageFrom=FROM, cutoverAt=CUT, fenceStartedAt=FENCE,
                      artifacts={}, inventory={}, phases={})
        for service, ids in (("Property", sorted(f.PROPERTY_REQUIRED)), ("Rental", sorted(f.RENTAL_REQUIRED))):
            note = service + "-synthetic.txt"
            self.put(note, b"synthetic fixture; not runtime evidence")
            self.d["inventory"][service] = dict(writerIds=ids, reviewEvidence=[note])
        for phase, when in (("before", BEFORE), ("after", AFTER)):
            service_docs = {}
            for service, doc in (("Property", self.p), ("Rental", self.r)):
                copy_doc = copy.deepcopy(doc)
                if phase == "after":
                    copy_doc["extractedAt"] = RECHECK
                filename = phase + "-" + service + ".json"
                self.put_json(filename, copy_doc)
                note = phase + "-" + service + "-synthetic.txt"
                self.put(note, (phase + " synthetic observation; not runtime evidence").encode())
                service_docs[service] = dict(
                    writerObservations={i: dict(outcome="BLOCKED_OR_ISOLATED", evidence=[note])
                                        for i in self.d["inventory"][service]["writerIds"]},
                    drainCounters=dict.fromkeys(f.COUNTERS, 0), drainEvidence=[note], manifest=filename)
            self.d["phases"][phase] = dict(observedAt=when, services=service_docs)

    def put(self, name, raw):
        (self.root / name).write_bytes(raw)
        self.d["artifacts"][name] = f.digest(raw)

    def put_json(self, name, obj):
        self.put(name, json.dumps(obj).encode())

    def run_check(self):
        (self.root / "descriptor.json").write_text(json.dumps(self.d), encoding="utf-8")
        return f.inspect(self.root, "descriptor.json", diagnostic=True)

    def phase(self, when="after", svc="Property"):
        return self.d["phases"][when]["services"][svc]

    def blocked(self, code):
        with self.assertRaisesRegex(m.Invalid, code):
            self.run_check()

    def test_consistent_is_never_authorization(self):
        out = self.run_check()
        self.assertEqual(out["result"], "DIAGNOSTIC_CONSISTENT_OBSERVATIONS")
        self.assertEqual(out["runtimeFence"], "NOT_VERIFIED")
        self.assertEqual(out["drain"], "NOT_VERIFIED")
        self.assertEqual(out["attestation"], "NOT_AUTHORIZED")
        self.assertEqual(out["liveE2E"], "NOT_AUTHORIZED")
        self.assertEqual(out["writerCounts"]["Property"], 26)
        self.assertEqual(out["writerCounts"]["Rental"], 27)

    def test_missing_property_writer(self):
        self.d["inventory"]["Property"]["writerIds"].remove("W01")
        self.blocked("PROPERTY_INVENTORY_INCOMPLETE")

    def test_missing_rental_inventory(self):
        del self.d["inventory"]["Rental"]
        self.blocked("INVENTORY_SERVICES")

    def test_missing_rental_http_writer(self):
        self.d["inventory"]["Rental"]["writerIds"].remove("H15")
        self.blocked("RENTAL_INVENTORY_INCOMPLETE")

    def test_missing_rental_internal_writer(self):
        self.d["inventory"]["Rental"]["writerIds"].remove("B02")
        self.blocked("RENTAL_INVENTORY_INCOMPLETE")

    def test_rental_missing_ack_writer_observation(self):
        del self.phase(svc="Rental")["writerObservations"]["B06"]
        self.blocked("WRITER_COVERAGE")

    def test_old_descriptor_version_refused(self):
        self.d["schemaVersion"] = 1
        self.blocked("VERSION")

    def test_zero_db_transactions_with_http_in_flight_blocks(self):
        self.phase(svc="Rental")["drainCounters"]["inFlightHttpRequestsOrResponses"] = 1
        self.blocked("DRAIN_NOT_ZERO_OR_UNKNOWN")

    def test_pending_ack_after_http_finishes_blocks(self):
        self.phase(svc="Rental")["drainCounters"]["pendingAckHandlers"] = 1
        self.blocked("DRAIN_NOT_ZERO_OR_UNKNOWN")

    def test_unresolved_delivery_work_blocks(self):
        self.phase()["drainCounters"]["unresolvedSnapshotOrDeliveryWork"] = 1
        self.blocked("DRAIN_NOT_ZERO_OR_UNKNOWN")

    def test_missing_writer_observation(self):
        del self.phase()["writerObservations"]["B06"]
        self.blocked("WRITER_COVERAGE")

    def test_unknown_fence(self):
        self.phase()["writerObservations"]["W01"]["outcome"] = "UNKNOWN"
        self.blocked("WRITER_NOT_FENCED")

    def test_missing_artifact(self):
        self.phase()["drainEvidence"] = ["missing.txt"]
        self.blocked("ARTIFACT_MISSING")

    def test_changed_artifact(self):
        (self.root / "Property-synthetic.txt").write_bytes(b"changed")
        self.blocked("ARTIFACT_HASH_MISMATCH")

    def test_path_escape(self):
        self.d["artifacts"]["../escape.txt"] = "a"*64
        self.phase()["drainEvidence"] = ["../escape.txt"]
        self.blocked("ARTIFACT_NAME")

    def test_each_nonzero_counter_blocks(self):
        for field in f.COUNTERS:
            with self.subTest(field=field):
                self.phase()["drainCounters"][field] = 1
                self.blocked("DRAIN_NOT_ZERO_OR_UNKNOWN")
                self.phase()["drainCounters"][field] = 0

    def test_boolean_is_not_zero(self):
        self.phase()["drainCounters"]["activeLeases"] = False
        self.blocked("DRAIN_NOT_ZERO_OR_UNKNOWN")

    def test_missing_counter(self):
        del self.phase()["drainCounters"]["unresolvedIntents"]
        self.blocked("DRAIN_NOT_ZERO_OR_UNKNOWN")

    def test_cutover_before_drain_observation(self):
        self.d["phases"]["before"]["observedAt"] = RECHECK
        self.blocked("PHASE_TIME_ORDER")

    def test_candidate_mismatch(self):
        self.d["candidateShas"]["Rental"] = "d"*40
        self.blocked("MANIFEST_BINDING")

    def test_manifest_mismatch(self):
        late = copy.deepcopy(self.r)
        late["extractedAt"] = RECHECK
        late["occupancies"] = []
        self.put_json("after-Rental.json", late)
        self.blocked("RECONCILIATION_MISMATCH")

    def test_both_manifests_match_but_drift_still_blocks(self):
        late = copy.deepcopy(self.p)
        late["extractedAt"] = RECHECK
        late["currentRooms"].append(dict(propertyId=P, roomId="00000000-0000-0000-0000-000000000099",
                                         status="AVAILABLE"))
        self.put_json("after-Property.json", late)
        self.blocked("MANIFEST_DRIFT")

    def test_same_export_not_recheck(self):
        self.put_json("after-Property.json", self.p)
        self.blocked("EXTRACTION_TIME_ORDER")

    def test_reused_drain_evidence(self):
        self.phase()["drainEvidence"] = self.phase("before")["drainEvidence"]
        self.blocked("DRAIN_EVIDENCE_REUSED")

    def test_unreferenced_artifact(self):
        self.put("extra.txt", b"extra")
        self.blocked("UNREFERENCED_ARTIFACT")

    def test_extra_writer_requires_observation(self):
        self.d["inventory"]["Property"]["writerIds"].append("W-new")
        self.blocked("WRITER_COVERAGE")


class BoundFreezeTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        import os
        from test_manifest import m
        path=os.environ.get("BE60_REVIEW_ARCHIVE")
        if not path:raise unittest.SkipTest("Exact external review archive not supplied")
        cls.archive=Path(path).read_bytes()

    def bundle(self,case=1,negative_phase=None,drift=False):
        from test_manifest import review_fixture
        temp=tempfile.TemporaryDirectory();self.addCleanup(temp.cleanup);root=Path(temp.name)
        files={};anchors={};phases={};inventory={}
        def put(name,raw):files[name]=raw
        for service,ids in (("Property",f.PROPERTY_REQUIRED),("Rental",f.RENTAL_REQUIRED)):
            note=service+"-inventory.txt";put(note,b"synthetic inventory");inventory[service]=dict(writerIds=sorted(ids),reviewEvidence=[note])
        for phase in ("before","after"):
            times={"Property":"2026-11-03T00:03:00.000000Z","Rental":"2026-11-03T00:04:00.000000Z"} if phase=="after" else None
            part,bname,pin,ctx,binding=review_fixture(self.archive,case,action="FREEZE_DRAIN",phase=phase,suffix=phase+"-",after_times=times,negative=(phase==negative_phase),drift=drift and phase=="after")
            files.update(part);anchors[phase]=pin;services={}
            for service,role in (("Property","propertyObservation"),("Rental","rentalProjection")):
                note=phase+"-"+service+"-drain.txt";put(note,b"synthetic drain")
                services[service]=dict(writerObservations={i:dict(outcome="BLOCKED_OR_ISOLATED",evidence=[note]) for i in inventory[service]["writerIds"]},drainCounters=dict.fromkeys(f.COUNTERS,0),drainEvidence=[note],manifest=binding[role]["name"])
            phases[phase]=dict(observedAt="2026-11-02T23:59:00.000000Z" if phase=="before" else "2026-11-03T00:05:00.000000Z",services=services,binding=bname)
        d=dict(schemaVersion=3,qaRunId=ctx["qaRunId"],propertyId=ctx["propertyId"],candidateShas=dict(ctx["sourceCandidates"],Auth="c"*40),coverageFrom=ctx["coverageFrom"],cutoverAt=ctx["cutoverAt"],fenceStartedAt="2026-11-02T23:50:00.000000Z",inventory=inventory,phases=phases,artifacts={k:f.digest(v) for k,v in files.items()})
        for k,v in files.items():(root/k).write_bytes(v)
        (root/"descriptor.json").write_bytes(m.canonical_bytes(d))
        return root,anchors,d

    def run_case(self,case=1,phase=None):
        root,anchors,_=self.bundle(case,phase)
        return f.inspect(root,"descriptor.json",trusted_anchors=anchors,checker_sha="c"*40,archive_bytes=self.archive)

    def test_r17_before_raw_mismatch(self):
        with self.assertRaisesRegex(m.Invalid,"^RAW_SHA256_MISMATCH$"):self.run_case(17,"before")

    def test_r18_after_raw_mismatch(self):
        with self.assertRaisesRegex(m.Invalid,"^RAW_SHA256_MISMATCH$"):self.run_case(17,"after")

    def test_r19_before_omission(self):
        with self.assertRaisesRegex(m.Invalid,"^ANOMALY_NOT_CARRIED_FORWARD:ORPHAN_RENTAL_CHECKOUT$"):self.run_case(18,"before")

    def test_r20_after_omission(self):
        with self.assertRaisesRegex(m.Invalid,"^ANOMALY_NOT_CARRIED_FORWARD:ORPHAN_RENTAL_CHECKOUT$"):self.run_case(18,"after")

    def test_r21_missing_phase_anchor(self):
        root,anchors,_=self.bundle();del anchors["before"]
        with self.assertRaisesRegex(m.Invalid,"TRUSTED_PHASE_ANCHORS_REQUIRED"):f.inspect(root,"descriptor.json",trusted_anchors=anchors,checker_sha="c"*40,archive_bytes=self.archive)

    def test_r22_bound_phases(self):
        self.assertEqual(self.run_case()["result"],"CONSISTENT_OBSERVATIONS")

    def test_r23_individually_valid_but_manifest_drift(self):
        root,anchors,_=self.bundle(drift=True)
        with self.assertRaisesRegex(m.Invalid,"^MANIFEST_DRIFT$"):
            f.inspect(root,"descriptor.json",trusted_anchors=anchors,checker_sha="c"*40,archive_bytes=self.archive)

    def test_r33_malformed_phase_binding(self):
        root,anchors,d=self.bundle();name=d["phases"]["after"]["binding"]
        bad=b'{"x":0,"x":1}';(root/name).write_bytes(bad);d["artifacts"][name]=f.digest(bad);(root/"descriptor.json").write_bytes(m.canonical_bytes(d))
        with self.assertRaisesRegex(m.Invalid,"DUPLICATE_JSON_KEY"):
            f.inspect(root,"descriptor.json",trusted_anchors=anchors,checker_sha="c"*40,archive_bytes=self.archive)


if __name__ == "__main__":
    unittest.main()
