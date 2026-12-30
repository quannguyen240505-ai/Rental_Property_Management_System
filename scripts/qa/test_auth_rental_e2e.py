import datetime
import unittest
from unittest.mock import patch
import auth_rental_e2e as probe

class GuardTest(unittest.TestCase):
    def test_origin_restricts_host_ports_and_paths(self):
        self.assertEqual(18081, probe.origin("http://127.0.0.1:18081"))
        for value in ("https://127.0.0.1:18081", "http://localhost:18081",
                      "http://127.0.0.1:3306", "http://127.0.0.1:3307",
                      "http://127.0.0.1:18081/path", "http://127.0.0.1:18081?x=y",
                      "http://user@127.0.0.1:18081", "http://example.com:18081"):
            with self.subTest(value=value), self.assertRaises(probe.Failure):
                probe.origin(value)

    def test_sha_and_uuid_validation(self):
        self.assertEqual("a" * 40, probe.sha("a" * 40))
        for value in ("dev", "abc", "A" * 40):
            with self.assertRaises(probe.Failure):
                probe.sha(value)
        for value in ("00000000-0000-0000-0000-000000000000", "invalid", None):
            with self.assertRaises(probe.Failure):
                probe.canonical_uuid(value)

    def test_duplicate_json_and_unexpected_status_rejected(self):
        with self.assertRaises(probe.Failure):
            probe.unique_pairs([("eligible", False), ("eligible", True)])
        with self.assertRaises(probe.Failure):
            probe.expect((302, None), 200, "redirect")

    def test_no_network_without_acknowledgement(self):
        with patch.dict(probe.os.environ, {}, clear=True), patch.object(probe, "call") as call:
            with self.assertRaises(probe.Failure):
                probe.run(None, [])
            call.assert_not_called()

    def test_evidence_requires_fresh_utc_and_exact_identity(self):
        target = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        contract = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        now = datetime.datetime.now(datetime.timezone.utc)
        data = {"eligible": True, "reasonCode": "ELIGIBLE", "targetUserId": target,
                "contractId": contract, "tenantProfileId": target, "activationOperationId": contract,
                "occupancyId": contract, "contractVersion": 4, "verifiedAt": now.isoformat()}
        probe.positive(data, target, contract)
        for changed in ({"eligible": 1}, {"contractVersion": True}, {"contractId": target},
                        {"verifiedAt": (now - datetime.timedelta(seconds=30)).isoformat()}):
            with self.assertRaises(probe.Failure):
                probe.positive(dict(data, **changed), target, contract)

if __name__ == "__main__":
    unittest.main()
