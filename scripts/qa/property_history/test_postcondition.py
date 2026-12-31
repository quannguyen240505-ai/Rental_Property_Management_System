"""Synthetic observations only. No DB calls, mutation or real identities."""
import copy
import contextlib
import io
import tempfile
from pathlib import Path
import json
import unittest

import manifest as m
import postcondition as pc
from freeze_drain import digest
from test_manifest import fixture, uid, FROM, CUT, EX

RECONCILED = "2026-01-03T00:02:00Z"
ATTEMPT = "2026-01-03T00:03:00Z"
AFTER = "2026-01-03T00:04:00Z"


class TransitionTests(unittest.TestCase):
    def setUp(self):
        p, r = fixture()
        self.row = dict(propertyId=p["propertyId"], coverageFrom=FROM, cutoverAt=CUT,
                        reconciledAt=RECONCILED, attestationId=uid(500), state="VERIFIED")
        p1, r1 = copy.deepcopy(p), copy.deepcopy(r)
        p1["coverageRows"] = [copy.deepcopy(self.row)]
        p1["extractedAt"] = r1["extractedAt"] = AFTER
        self.docs = dict(propertyBefore=p, propertyAfter=p1, rentalBefore=r, rentalAfter=r1)
        self.expected = dict(schemaVersion=1, action="FIRST_PROVISION", qaRunId=p["qaRunId"],
                             propertyId=p["propertyId"], attemptedAt=ATTEMPT,
                             expectedCoverage=copy.deepcopy(self.row), beforeSha256={})
        self.bind()

    def pack(self):
        return {k: (doc, digest(json.dumps(doc, sort_keys=True).encode())) for k, doc in self.docs.items()}

    def bind(self):
        self.expected["beforeSha256"] = {k: h for k, (_, h) in self.pack().items() if k.endswith("Before")}

    def check(self):
        return pc.check_transition(self.expected, self.pack(), diagnostic=self.expected["action"]=="FIRST_PROVISION")

    def blocked(self, code):
        with self.assertRaisesRegex(m.Invalid, code):
            self.check()

    def revoke_fixture(self):
        p0, p1 = self.docs["propertyBefore"], self.docs["propertyAfter"]
        p0["extractedAt"] = RECONCILED
        p0["coverageRows"] = [copy.deepcopy(self.row)]
        p1["coverageRows"][0]["state"] = "REVOKED"
        self.expected["expectedCoverage"]["state"] = "REVOKED"
        self.expected["action"] = "REVOKE"
        del self.docs["rentalBefore"], self.docs["rentalAfter"]
        self.bind()

    def test_provision_observed_never_authorization(self):
        out = self.check()
        self.assertEqual(out["result"], "DIAGNOSTIC_EXPECTED_TRANSITION_OBSERVED")
        for k in ("runtimeFence", "commitProvenance", "deliverySafety"):
            self.assertEqual(out[k], "NOT_VERIFIED")
        self.assertEqual(out["attestation"], "NOT_AUTHORIZED")

    def test_revoke_observed_only(self):
        self.revoke_fixture()
        self.assertEqual(self.check()["result"], "EXPECTED_TRANSITION_OBSERVED")

    def test_wrong_attestation(self):
        self.docs["propertyAfter"]["coverageRows"][0]["attestationId"] = uid(501)
        self.blocked("EXPECTED_COVERAGE_MISMATCH")

    def test_missing_coverage(self):
        self.docs["propertyAfter"]["coverageRows"] = []
        self.blocked("EXPECTED_COVERAGE_MISMATCH")

    def test_two_coverage_rows(self):
        self.docs["propertyAfter"]["coverageRows"].append(copy.deepcopy(self.row))
        self.blocked("EXPECTED_COVERAGE_MISMATCH")

    def test_existing_coverage_blocks_first(self):
        self.docs["propertyBefore"]["coverageRows"] = [copy.deepcopy(self.row)]
        self.bind()
        self.blocked("FIRST_COVERAGE_ALREADY_EXISTS")

    def test_revoke_changes_only_state(self):
        self.revoke_fixture()
        self.docs["propertyAfter"]["coverageRows"][0]["reconciledAt"] = ATTEMPT
        self.blocked("EXPECTED_COVERAGE_MISMATCH")

    def test_revoke_missing_before(self):
        self.revoke_fixture()
        self.docs["propertyBefore"]["coverageRows"] = []
        self.bind()
        self.blocked("REVOKE_PRIOR_ROW_MISMATCH")

    def test_revoke_already_revoked_not_new_transition(self):
        self.revoke_fixture()
        self.docs["propertyBefore"]["coverageRows"][0]["state"] = "REVOKED"
        self.bind()
        self.blocked("REVOKE_PRIOR_ROW_MISMATCH")

    def test_revoke_does_not_require_clean_ledger(self):
        self.revoke_fixture()
        for k in self.docs:
            self.docs[k]["operations"] = []
        self.bind()
        self.assertEqual(self.check()["result"], "EXPECTED_TRANSITION_OBSERVED")

    def test_ledger_drift_blocks(self):
        self.docs["propertyAfter"]["operations"] = []
        self.blocked("PROPERTY_PROJECTION_DRIFT")

    def test_rental_drift_blocks_even_if_matched(self):
        # Changed projection metadata is drift even when reconciliation matches.
        self.docs["rentalAfter"]["extraEvidence"] = "new"
        self.blocked("RENTAL_PROJECTION_DRIFT")

    def test_reconciliation_mismatch_initial(self):
        for k in ("rentalBefore", "rentalAfter"):
            self.docs[k]["occupancies"] = []
        self.bind()
        self.blocked("INITIAL_RECONCILIATION")

    def test_reconciliation_mismatch_final(self):
        self.docs["rentalAfter"]["occupancies"] = []
        self.blocked("FINAL_RECONCILIATION")

    def test_all_four_snapshots_required(self):
        del self.docs["rentalAfter"]
        self.blocked("SNAPSHOT_ROLES")

    def test_before_hash_binds_bytes(self):
        self.docs["propertyBefore"]["candidateSha"] = "f"*40
        self.blocked("BEFORE_HASH_MISMATCH")

    def test_target_drift_blocks(self):
        self.docs["propertyAfter"]["qaTarget"]["schema"] = "rental_property_history_qa_other"
        self.blocked("PROPERTY_PROJECTION_DRIFT")

    def test_main_port_refused(self):
        self.docs["propertyAfter"]["qaTarget"]["port"] = 3306
        self.blocked("QA_TARGET")

    def test_attempt_time_wrong(self):
        self.expected["attemptedAt"] = "2026-01-03T00:05:00Z"
        self.blocked("ATTEMPT_TIME_ORDER")

    def test_no_independent_recheck(self):
        for doc in self.docs.values():
            doc["extractedAt"] = ATTEMPT
        self.bind()
        self.blocked("NO_INDEPENDENT_RECHECK_TIME")

    def test_boundary_change_rejected(self):
        self.expected["expectedCoverage"]["coverageFrom"] = CUT
        self.blocked("COVERAGE_BOUNDARY")

    def test_provision_reconciled_before_initial_export(self):
        self.expected["expectedCoverage"]["reconciledAt"] = CUT
        self.docs["propertyAfter"]["coverageRows"][0]["reconciledAt"] = CUT
        self.blocked("RECONCILED_BEFORE_EXPORT")

    def test_provision_reconciled_after_attempt(self):
        self.expected["expectedCoverage"]["reconciledAt"] = AFTER
        self.docs["propertyAfter"]["coverageRows"][0]["reconciledAt"] = AFTER
        self.blocked("RECONCILED_AFTER_ATTEMPT")

    def test_cli_reads_only_and_reports_hashes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            pairs = {}
            for key, doc in self.docs.items():
                path = root / (key + ".json")
                path.write_bytes(json.dumps(doc, sort_keys=True).encode())
                pairs[key] = path
            descriptor = root / "expected.json"
            descriptor.write_text(json.dumps(self.expected), encoding="utf-8")
            before = {f.name: f.read_bytes() for f in root.iterdir()}
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                rc = pc.main(["--diagnostic", "--expected", str(descriptor),
                              "--property-before", str(pairs["propertyBefore"]),
                              "--property-after", str(pairs["propertyAfter"]),
                              "--rental-before", str(pairs["rentalBefore"]),
                              "--rental-after", str(pairs["rentalAfter"])])
            self.assertEqual(rc, 0)
            report = json.loads(out.getvalue())
            self.assertEqual(report["expectedSha256"], digest(before["expected.json"]))
            self.assertNotIn(self.row["attestationId"], out.getvalue())
            self.assertEqual(before, {f.name: f.read_bytes() for f in root.iterdir()})

    def test_cli_non_object_descriptor_blocks(self):
        for value in ([], None, 42, "REVOKE"):
            with self.subTest(value=value), tempfile.TemporaryDirectory() as tmp:
                descriptor = Path(tmp) / "expected.json"
                descriptor.write_text(json.dumps(value), encoding="utf-8")
                out, err = io.StringIO(), io.StringIO()
                with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                    rc = pc.main(["--expected", str(descriptor)])
                self.assertEqual(rc, 2)
                self.assertEqual(out.getvalue(), "")
                self.assertEqual(json.loads(err.getvalue())["finding"], "EXPECTED_FIELDS")

    def test_cli_missing_file_blocks(self):
        with tempfile.TemporaryDirectory() as tmp, contextlib.redirect_stderr(io.StringIO()) as out:
            missing = str(Path(tmp) / "missing.json")
            self.assertEqual(pc.main(["--expected", missing, "--property-before", missing,
                                      "--property-after", missing]), 2)
            self.assertEqual(json.loads(out.getvalue())["attestation"], "NOT_AUTHORIZED")

    def test_run_mismatch(self):
        self.docs["rentalAfter"]["qaRunId"] = "different"
        self.blocked("RUN_PROPERTY_BINDING")


class BoundTransitionTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        import os
        path=os.environ.get("BE60_REVIEW_ARCHIVE")
        if not path:raise unittest.SkipTest("Exact external review archive not supplied")
        cls.archive=Path(path).read_bytes()

    def bundle(self,case=1,negative_phase=None):
        from test_manifest import review_fixture
        before,bname,bpin,ctx,binding=review_fixture(self.archive,case,action="FIRST_PROVISION",phase="before",suffix="before-",negative=negative_phase=="before")
        row=dict(propertyId=ctx["propertyId"],coverageFrom=ctx["coverageFrom"],cutoverAt=ctx["cutoverAt"],reconciledAt="2026-11-03T00:02:00.000000Z",attestationId=uid(500),state="VERIFIED")
        after,aname,apin,_,abinding=review_fixture(self.archive,case,action="FIRST_PROVISION",phase="after",suffix="after-",after_coverage=row,after_times={"Property":"2026-11-03T00:04:00.000000Z","Rental":"2026-11-03T00:05:00.000000Z"},negative=negative_phase=="after")
        files=dict(before,**after)
        expected=dict(schemaVersion=2,action="FIRST_PROVISION",qaRunId=ctx["qaRunId"],propertyId=ctx["propertyId"],attemptedAt="2026-11-03T00:03:00.000000Z",expectedCoverage=row,beforeSha256=dict(propertyBefore=binding["propertyObservation"]["sha256"],rentalBefore=binding["rentalProjection"]["sha256"]),beforeBinding=dict(name=bname,sha256=digest(before[bname])))
        files["expected.json"]=m.canonical_bytes(expected);eh=digest(files["expected.json"])
        receipt=dict(schemaVersion=1,action="FIRST_PROVISION_AFTER_RECEIPT",expectedDescriptorSha256=eh,afterBinding=dict(name=aname,sha256=digest(after[aname])),afterSha256=dict(propertyAfter=abinding["propertyObservation"]["sha256"],rentalAfter=abinding["rentalProjection"]["sha256"]))
        files["receipt.json"]=m.canonical_bytes(receipt)
        return files,eh,digest(files["receipt.json"]),bpin,apin

    def run_case(self,case=1,phase=None):
        files,eh,ah,bpin,apin=self.bundle(case,phase)
        return pc.inspect_first_provision(files.__getitem__,"expected.json","receipt.json",eh,ah,bpin,apin,"c"*40,self.archive)

    def test_r24_before_raw_mismatch(self):
        with self.assertRaisesRegex(m.Invalid,"^RAW_SHA256_MISMATCH$"):self.run_case(17,"before")

    def test_r25_after_raw_mismatch(self):
        with self.assertRaisesRegex(m.Invalid,"^RAW_SHA256_MISMATCH$"):self.run_case(17,"after")

    def test_r26_before_omission(self):
        with self.assertRaisesRegex(m.Invalid,"^ANOMALY_NOT_CARRIED_FORWARD:ORPHAN_RENTAL_CHECKOUT$"):self.run_case(18,"before")

    def test_r27_after_omission(self):
        with self.assertRaisesRegex(m.Invalid,"^ANOMALY_NOT_CARRIED_FORWARD:ORPHAN_RENTAL_CHECKOUT$"):self.run_case(18,"after")

    def test_r28_legacy_not_accepted(self):
        p,r=fixture()
        with self.assertRaisesRegex(m.Invalid,"PROVENANCE_REQUIRED"):pc.check_transition(dict(action="FIRST_PROVISION"),{})

    def test_r29_bound_transition(self):
        out=self.run_case();self.assertEqual(out["result"],"EXPECTED_TRANSITION_OBSERVED");self.assertEqual(out["attestation"],"NOT_AUTHORIZED")

    def test_r29_stale_receipt_digest(self):
        files,eh,ah,bpin,apin=self.bundle();receipt=m.decode(files["receipt.json"]);receipt["expectedDescriptorSha256"]="0"*64;files["receipt.json"]=m.canonical_bytes(receipt)
        with self.assertRaisesRegex(m.Invalid,"AFTER_RECEIPT_BINDING"):
            pc.inspect_first_provision(files.__getitem__,"expected.json","receipt.json",eh,digest(files["receipt.json"]),bpin,apin,"c"*40,self.archive)

    def test_r33_malformed_after_receipt(self):
        files,eh,ah,bpin,apin=self.bundle();files["receipt.json"]=b'{"x":NaN}'
        with self.assertRaisesRegex(m.Invalid,"INVALID_JSON_CONSTANT"):
            pc.inspect_first_provision(files.__getitem__,"expected.json","receipt.json",eh,digest(files["receipt.json"]),bpin,apin,"c"*40,self.archive)


if __name__ == "__main__":
    unittest.main()
