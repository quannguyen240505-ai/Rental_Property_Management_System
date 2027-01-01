"""Calibrate on RAW calibration queries only, freeze, then evaluate both views."""
import argparse
from collections import defaultdict
import json
import math

from dataset import COUNTS, fingerprint, load, matches
from metrics import case_metrics, ratio, summarize
from retrieval import CE_K, filter_relevance
from run_benchmark import dump, output_directory

METHODS = {"A_keyword": "keyword", "B_e5": "semantic", "C_rrf": "hybrid", "D_ce": "reranked"}
E_METHOD = "E_ce_filter"
MAX_CALIBRATION_FALSE_EMPTY = 0.10


def point(queries, raw, threshold, view="raw"):
    tp = fp = tn = fn = false_empty = none_rejected = no_match_rejected = ood_rejected = 0
    positive_queries = negative_queries = no_match = ood = 0
    for q in queries:
        ranking = raw[q["id"]][view]["reranked"]
        passes = filter_relevance(ranking, threshold)
        accepted = {row["id"] for row in passes}
        for row in ranking[:CE_K]:
            relevant = row["id"] in q["grades"]
            if row["id"] in accepted:
                tp += relevant
                fp += not relevant
            else:
                fn += relevant
                tn += not relevant
        if q["grades"]:
            positive_queries += 1
            false_empty += not passes
        else:
            negative_queries += 1
            none_rejected += not passes
        if q["category"] == "no_matching":
            no_match += 1
            no_match_rejected += not passes
        if q["category"] == "out_of_domain":
            ood += 1
            ood_rejected += not passes
    return {"threshold": threshold, "precision": ratio(tp, tp + fp), "recall": ratio(tp, tp + fn),
            "f1": ratio(2 * tp, 2 * tp + fp + fn), "tp": tp, "fp": fp, "tn": tn, "fn": fn,
            "false_empty_rate": ratio(false_empty, positive_queries),
            "negative_rejection_rate": ratio(none_rejected, negative_queries),
            "no_match_rejection_rate": ratio(no_match_rejected, no_match),
            "out_of_domain_rejection_rate": ratio(ood_rejected, ood)}


def calibration(queries, raw):
    calibration_queries = [q for q in queries if q["split"] == "calibration"]
    scores = sorted({row["logit"] for q in calibration_queries for row in raw[q["id"]]["raw"]["reranked"][:CE_K]})
    if not scores:
        raise ValueError("Cannot calibrate without a Cross-Encoder candidate")
    all_pass = math.nextafter(scores[0], -math.inf)
    thresholds = [all_pass, *scores, math.nextafter(scores[-1], math.inf)]
    points = [point(calibration_queries, raw, t) for t in thresholds]
    baseline = points[0]
    permitted = [p for p in points if p["false_empty_rate"] <= MAX_CALIBRATION_FALSE_EMPTY
                 and p["negative_rejection_rate"] > baseline["negative_rejection_rate"]]
    chosen = max(permitted or points, key=lambda p: (p["f1"] or 0.0, p["recall"] or 0.0,
                                                     p["negative_rejection_rate"], -p["threshold"]))
    return {"calibration_view": "raw", "selection_rule": "require false-empty <= 10% and improve negative rejection "
            "over unfiltered scored prefix, then maximize candidate F1, recall, rejection, and prefer lower threshold "
            "on ties. If no operating point qualifies, report max F1 as diagnostic only.",
            "exact_code_bypass": True, "eligible_diagnostic_point_found": bool(permitted),
            "scored_prefix_without_filter": baseline, "selected": chosen, "sweep": points}


def outcome(q, ranking, metric, rooms):
    reasons = []
    if metric["hard_violations"]:
        reasons.append("hard_filter_violation")
    if metric["positive"]:
        if metric["rejected"]:
            reasons.append("false_empty")
        elif not metric["top1"]:
            reasons.append("incorrect_top1")
        if not metric["candidate_recall10"]:
            reasons.append("no_relevant_in_candidate_pool")
    elif ranking:
        reasons.append("unexpected_results")
    if metric["mandatory_violations"]:
        reasons.append("mandatory_constraint_violation_in_top5")
    if not reasons:
        return None
    shown = []
    for rid in ranking[:5]:
        if rid not in rooms:
            shown.append({"id": rid, "grade": 0, "violated": ["unknown_room"]})
            continue
        shown.append({"code": rooms[rid]["code"], "grade": q["grades"].get(rid, 0),
                      "violated": [c for c in q["mandatory"] if not matches(rooms[rid], c)]})
    return {"id": q["id"], "category": q["category"], "text": q["text"],
            "expected": [rooms[rid]["code"] for rid in q["relevant_room_ids"]],
            "expected_empty": q["expected_empty"], "observed_top5": shown, "reasons": reasons}


def evaluate(queries, rooms, raw, threshold):
    aggregate, failures = {}, []
    for split in ("calibration", "held_out"):
        aggregate[split] = {}
        for view in ("raw", "oracle"):
            views = aggregate[split][view] = {}
            for method in (*METHODS, E_METHOD):
                buckets = defaultdict(list)
                for q in queries:
                    if q["split"] != split:
                        continue
                    row = raw[q["id"]][view]
                    ranking = ([item["id"] for item in filter_relevance(row["reranked"], threshold)] if method == E_METHOD
                               else [item["id"] for item in row[METHODS[method]]])
                    pool = ([item["id"] for item in row["hybrid"][:CE_K]]
                            if method in {"D_ce", E_METHOD} else ranking[:CE_K])
                    metric = case_metrics(q, ranking, pool, set(row["eligible_ids"]), rooms)
                    buckets["overall"].append((q, metric))
                    buckets[q["category"]].append((q, metric))
                    issue = outcome(q, ranking, metric, rooms)
                    if issue:
                        failures.append(dict(issue, split=split, view=view, method=method))
                views[method] = {key: summarize(buckets[key]) for key in ("overall", *COUNTS)}
    return aggregate, failures


def main(output):
    rooms, queries, _ = load()
    target = output_directory(output)
    raw = json.loads((target / "raw_rankings.json").read_text(encoding="utf-8"))
    if raw["fixture_sha256"] != fingerprint():
        raise ValueError("Fixture differs from the one used for inference")
    selected = calibration(queries, raw["runs"])
    threshold = selected["selected"]["threshold"]
    # Write the selected rule first. Held-out labels are never read by calibration().
    dump(target / "calibration.json", selected)
    metrics, failures = evaluate(queries, {room["id"]: room for room in rooms}, raw["runs"], threshold)
    held = [q for q in queries if q["split"] == "held_out"]
    dump(target / "comparison.json", {"fixture_sha256": raw["fixture_sha256"], "selected_threshold": threshold,
         "held_out_pair_operating_points": {view: point(held, raw["runs"], threshold, view) for view in ("raw", "oracle")},
         "results": metrics})
    dump(target / "failed_queries.json", failures)

    for split in metrics:
        for view, methods in metrics[split].items():
            for label, rows in methods.items():
                overall = rows["overall"]
                print(split, view, label, "top1", round(overall["top1"], 4),
                      "ndcg5", round(overall["ndcg5"], 4), "negative FP", round(overall["false_positive_rate"], 4),
                      "hard violations", overall["hard_filter_violations"])
    if any(metric["overall"]["hard_filter_violations"] for split in metrics.values()
           for view in split.values() for metric in view.values()):
        raise ValueError("A method violated a hard filter")
    print("Selected raw logit", format(threshold, ".8f"), "at", len(selected["sweep"]), "sweep points")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True)
    main(parser.parse_args().output)
