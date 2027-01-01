import copy
import json
from pathlib import Path
import unittest

from calibrate import calibration, point
from dataset import hard_eligible, label, load, matches, structured_filters, validate
from latency import quantile, summarize as latency_summary
from metrics import case_metrics, summarize
from retrieval import filter_relevance, fuse, keyword, rerank, semantic


class DatasetTest(unittest.TestCase):
    def test_frozen_labels_split_and_unknown_absence(self):
        rooms, queries, split = load()
        self.assertEqual(len(rooms), 36)
        self.assertEqual(len(split["calibration"]), 60)
        self.assertEqual(len(split["held_out"]), 40)
        self.assertEqual(sum(q["expected_empty"] for q in queries), 24)
        unknown = next(r for r in rooms if r["code"] == "D406")
        self.assertIn("ac", unknown["unknown"])
        self.assertFalse(matches(unknown, {"type": "absent", "value": "ac"}))
        self.assertFalse(matches(unknown, {"type": "present", "value": "ac"}))
        self.assertFalse(hard_eligible(next(r for r in rooms if r["code"] == "A106"), {}))
        self.assertFalse(hard_eligible(next(r for r in rooms if r["code"] == "B206"), {}))
        self.assertEqual(structured_filters(queries[0], "oracle"), {})
        numeric = next(q for q in queries if q["category"] == "numeric_constraint")
        self.assertEqual(structured_filters(numeric, "raw"), {})
        self.assertEqual(structured_filters(numeric, "oracle"), {"max_rent": 2_000_000, "min_area": 20})

    def test_grade_preferences_and_label_tampering(self):
        rooms, queries, split = load()
        desired = next(q for q in queries if q["category"] == "long_multi_constraint")
        eligible = {r["code"]: label(r, desired) for r in rooms}
        self.assertEqual((eligible["A102"], eligible["A103"], eligible["A106"]), (1, 3, 0))
        path = Path(__file__).resolve().parents[1] / "fixtures" / "rooms.json"
        invalid = copy.deepcopy(queries)
        invalid[0]["grades"].clear()
        with self.assertRaisesRegex(ValueError, "Ground Truth mismatch"):
            validate(json.loads(path.read_text(encoding="utf-8")), invalid, split)


class RetrievalTest(unittest.TestCase):
    def test_shared_java_parity_cases(self):
        test_file = Path(__file__).with_name("parity_cases.json")
        data = json.loads(test_file.read_text(encoding="utf-8"))
        ids = [row["id"] for row in data["rooms"]]
        for row in data["cases"]:
            with self.subTest(query=row["query"]):
                keywords = keyword(row["query"], data["rooms"])
                self.assertEqual([match["score"] for match in keywords], row["keyword_scores"])
                self.assertEqual([match["id"] for match in keywords], [ids[i] for i in row["keyword_ids"]])
                output = fuse(keywords, [{"id": ids[i]} for i in row["semantic"]])
                self.assertEqual([match["id"] for match in output], [ids[i] for i in row["fusion"]])

    def test_semantic_threshold_tie_cap_and_oversize_fallback(self):
        rooms = [{"id": f"{index:04}"} for index in reversed(range(1001))]
        indexed = {r["id"]: [0.81, 0] for r in rooms}
        indexed["0000"] = [0.80, 0]
        self.assertEqual(semantic([1, 0], rooms, indexed), [])
        ranks = semantic([1, 0], rooms[1:], indexed)
        self.assertEqual(len(ranks), 30)
        self.assertEqual(ranks[0], {"id": "0001", "score": 0.905})
        self.assertEqual(ranks[-1]["id"], "0030")

    def test_reranker_preserves_exact_and_permitted_pool_and_tail(self):
        base = [{"id": str(i), "exact": i == 0} for i in range(12)]
        ranked = rerank(base, [0.0] + list(range(1, 10)))
        self.assertEqual([r["id"] for r in ranked], ["0", "9", "8", "7", "6", "5", "4", "3", "2", "1", "10", "11"])
        self.assertEqual([r["id"] for r in filter_relevance(ranked, 9)], ["0", "9"])


class MetricsTest(unittest.TestCase):
    def test_ranking_macro_and_negative_denominators(self):
        positive = {"category": "negation", "grades": {"a": 3, "c": 1}, "in_domain": True,
                    "mandatory": [{"type": "absent", "value": "ac"}]}
        rooms = {"a": {"absent": ["ac"]}, "b": {"absent": []}, "c": {"absent": ["ac"]}}
        p = case_metrics(positive, ["b", "a", "c"], ["a", "b"], {"a", "b", "c"}, rooms)
        self.assertEqual((p["top1"], p["hit3"], p["recall3"], p["mrr"], p["candidate_recall10"]), (0, 1, 1, 0.5, 0.5))
        self.assertAlmostEqual(p["precision5"], 0.4)
        self.assertAlmostEqual(p["ndcg5"], (7 / 1.584962500721156 + 0.5) / (7 + 1 / 1.584962500721156))
        negative = {"category": "no_matching", "grades": {}, "in_domain": True, "mandatory": []}
        n = case_metrics(negative, ["foreign"], [], set(), rooms)
        summary = summarize([(positive, p), (negative, n)])
        self.assertEqual(summary["hard_filter_violations"], 1)
        self.assertEqual(summary["no_match_rejection"], 0)
        self.assertEqual(summary["false_positive_rate"], 1)
        self.assertEqual(summary["false_empty_rate"], 0)
        self.assertIsNone(summary["out_of_domain_rejection"])
        self.assertAlmostEqual(summary["mandatory_violation_rate_at5"], 1 / 3)
        self.assertIsNone(summarize([(negative, n)])["top1"])

    def test_calibration_never_uses_held_out_scores_and_reports_pair_confusion(self):
        q1 = {"id": "a", "category": "negation", "grades": {"h": 3}, "split": "calibration"}
        q2 = {"id": "b", "category": "no_matching", "grades": {}, "split": "calibration"}
        q3 = {"id": "c", "category": "out_of_domain", "grades": {}, "split": "held_out"}
        raw = {"a": {"raw": {"reranked": [{"id": "h", "exact": False, "logit": 2.0},
                                           {"id": "i", "exact": False, "logit": -1.0}]}},
               "b": {"raw": {"reranked": [{"id": "j", "exact": False, "logit": 0.1}]}},
               "c": {"raw": {"reranked": [{"id": "k", "exact": False, "logit": 4.0}]}}}
        selected = calibration([q1, q2, q3], raw)
        self.assertEqual(selected["selected"]["threshold"], 2.0)
        raw["c"]["raw"]["reranked"][0]["logit"] = -20
        self.assertEqual(calibration([q1, q2, q3], raw), selected)
        held = point([q3], raw, selected["selected"]["threshold"])
        self.assertEqual((held["tn"], held["out_of_domain_rejection_rate"], held["false_empty_rate"]), (1, 1, None))

    def test_latency_percentiles(self):
        self.assertEqual(quantile([40, 0, 20], 0.5), 20)
        self.assertAlmostEqual(latency_summary([0, 100])["p99_ms"], 99)


if __name__ == "__main__":
    unittest.main()
