import copy
import math
import unittest

import common
from bm25 import Corpus, Evidence, exact_code
from collect_dense import normalized, raw_dot, validate_cache, passage
from common import E5_ID, E5_REVISION, cohorts, fixture_hashes, object_sha, protocol
from dataset import hard_eligible
from experiment import dense_candidates, dense_sorted, quality_guards
from gates import apply, dense_state, gate_pass


def room(rid, title="", description="", address="", code="", property_name=""):
    return {"id": rid, "code": code, "title": title, "description": description,
            "address": address, "property_name": property_name}


class BM25Test(unittest.TestCase):
    def setUp(self):
        self.settings = protocol()["bm25"]

    def test_flat_term_matches_closed_form_idf_and_length_normalization(self):
        corpus = Corpus([room("1", title="gác gác"), room("2", title="bếp")], self.settings)
        idf = math.log1p(1.5 / 1.5)
        expected = idf * 2.5 * 2 / (2 + 1.5 * (0.25 + 0.75 * 2 / 1.5))
        self.assertAlmostEqual(corpus.term_score("nfc", "1", "gác", False), expected)
        self.assertEqual(corpus.term_score("nfc", "2", "gác", False), 0)

    def test_bm25f_saturates_aggregated_field_tf_and_prefers_title(self):
        corpus = Corpus([room("1", title="điều hòa", description="hoa giấy"),
                         room("2", title="hoa giấy", description="điều hòa")], self.settings)
        flat = corpus.rank("điều hòa", ["1", "2"], field_aware=False)
        weighted = corpus.rank("điều hòa", ["1", "2"], field_aware=True)
        self.assertEqual(weighted[0]["id"], "1")
        self.assertGreater(weighted[0]["score"] - weighted[1]["score"], flat[0]["score"] - flat[1]["score"])
        for row in (flat, weighted):
            self.assertTrue(all(r["score"] > 0 for r in row))

    def test_folded_passport_collision_is_not_strong_keyword_evidence(self):
        corpus = Corpus([room("hcm", title="Căn nhà", address="Thành phố Hồ Chí Minh")], self.settings)
        self.assertEqual(corpus.rank("cách làm hộ chiếu", ["hcm"], stream="nfc"), [])
        self.assertEqual(corpus.rank("cách làm hộ chiếu", ["hcm"], stream="folded")[0]["id"], "hcm")
        e = corpus.evidence(corpus.query("cách làm hộ chiếu"), "hcm")
        self.assertEqual((e.matched, e.coverage, e.nfc_matches), (1, .5, 0))
        self.assertTrue(e.place_only)
        self.assertFalse(e.passes(.25))
        self.assertTrue(corpus.evidence(corpus.query("tìm phòng ở thành phố Hồ Chí Minh"), "hcm").passes(.75))

    def test_exact_code_priority_survives_accent_and_scope(self):
        corpus = Corpus([room("a", title="Thông thường", code="Đ-201"),
                         room("b", title="D 201 D 201", code="B202")], self.settings)
        rows = corpus.rank("  D-201 ", ["b", "a"], field_aware=True)
        self.assertTrue(exact_code("D-201", "Đ-201"))
        self.assertTrue(rows[0]["exact"])
        self.assertEqual([row["id"] for row in rows], ["a", "b"])
        self.assertEqual([row["id"] for row in corpus.rank("D-201", ["b"])], ["b"])


class GateTest(unittest.TestCase):
    combined = {"dense_margin": 0.015, "missing_coverage_floor": .75}
    strong = Evidence(4, 2, .5, 2, 2, False, False, True)
    weak = Evidence(3, 1, 1/3, 0, 0, True, False, True)

    def test_separates_below_threshold_missing_and_unavailable(self):
        self.assertEqual(dense_state({"r": .89}, "r", .9, True), "below_threshold")
        self.assertEqual(dense_state({}, "r", .9, True), "missing_dense")
        self.assertEqual(dense_state({"r": .91}, "r", .9, False), "ai_unavailable")
        for state in ("missing_dense", "below_threshold"):
            self.assertFalse(gate_pass("strict_dense", state, .89, self.strong, .9, .5, self.combined))
        self.assertTrue(gate_pass("strict_dense", "ai_unavailable", None, self.strong, .9, .5, self.combined))
        self.assertTrue(gate_pass("keyword_or_dense", "below_threshold", .89, self.strong, .9, .5, self.combined))
        self.assertFalse(gate_pass("combined", "missing_dense", None, self.strong, .9, .5, self.combined))
        self.assertTrue(gate_pass("combined", "below_threshold", .889, self.strong, .9, .5, self.combined))
        self.assertFalse(gate_pass("combined", "above_or_equal", .96, self.weak, .9, .5, self.combined))

    def test_exact_exception_applies_only_to_allowed_room(self):
        cfg = {"rule":"strict_dense","threshold":.905,"coverage":.5,"exact_exception":True}
        rows = [{"id": "published", "exact": True}, {"id": "unpublished", "exact": True}]
        result, audit = apply(rows, {"published"}, {}, {"published":self.weak}, cfg, self.combined)
        self.assertEqual(result, [rows[0]])
        self.assertEqual(audit["exact_bypass"], 1)
        self.assertEqual(audit["rejected"], {"outside_hard_filters":1})
        cfg["exact_exception"] = False
        self.assertEqual(apply(rows, {"published"}, {}, {"published":self.weak}, cfg, self.combined)[0], [])

    def test_no_false_empty_override_in_quality_guards(self):
        baseline = {"overall":{"top1":.7,"ndcg5":.75,"false_empty_rate":0,
                               "no_match_rejection":0,"out_of_domain_rejection":0,"hard_filter_violations":0}}
        candidate = copy.deepcopy(baseline)
        candidate["overall"].update(false_empty_rate=.2,no_match_rejection=.8,out_of_domain_rejection=.9)
        guards = quality_guards(candidate, baseline, [], protocol()["calibration"])
        self.assertFalse(guards["false_empty"])
        self.assertTrue(guards["out_of_domain_rejection"])


class DenseTest(unittest.TestCase):
    def test_pre_threshold_cosine_and_semantic_limits(self):
        self.assertAlmostEqual(raw_dot([1, 0], [.78, .2]), .78)
        self.assertAlmostEqual(normalized(.78), .89)
        rows = dense_sorted({"passing":.907,"lower":.89})
        base = protocol()["baseline"]
        self.assertEqual([x["id"] for x in dense_candidates(rows, 2, base, .905)], ["passing"])
        self.assertEqual([x["id"] for x in dense_candidates(rows, 2, base, .89)], ["passing", "lower"])
        self.assertEqual(dense_candidates(rows, 1001, base, .89), [])

    def test_cache_refuses_missing_scores_or_passage_changes(self):
        rooms, queries = cohorts()["main"]
        q = queries[0]
        eligibles = [r["id"] for r in rooms if hard_eligible(r, {})]
        fixture = {"fixture_sha256": fixture_hashes()}
        data = {name:{"structured_filters":{},"eligible_ids":eligibles} for name in ("raw","oracle")}
        scores = {rid:{"cosine":.7,"normalized":normalized(.7)} for rid in eligibles}
        cache = {**fixture, "environment":{"models":{"e5":{"id":E5_ID,"revision":E5_REVISION,"dimension":384,"version_suffix":"room-v1"}}},
                 "cohorts":{"main":{"room_text_sha256":{r["id"]:object_sha(passage(r)) for r in rooms},
                                    "queries":{q["id"]:{"text_sha256":object_sha(q["text"]),
                                                        "views":data,"all_raw_eligible_scores":scores}}}}}
        validate_cache(cache, fixture, {"main":(rooms,[q])})
        altered = copy.deepcopy(cache)
        altered["cohorts"]["main"]["queries"][q["id"]]["all_raw_eligible_scores"].pop(eligibles[0])
        with self.assertRaisesRegex(ValueError,"Incomplete"):
            validate_cache(altered, fixture, {"main":(rooms,[q])})
        changed = copy.deepcopy(rooms)
        changed[0]["description"] += " change"
        with self.assertRaisesRegex(ValueError,"room/query fixture"):
            validate_cache(cache, fixture, {"main":(changed,[q])})


if __name__ == "__main__":
    unittest.main()
