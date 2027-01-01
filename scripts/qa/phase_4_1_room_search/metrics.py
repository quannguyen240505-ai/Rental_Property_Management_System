"""Ranking, rejection and constraint metrics. None represents an empty denominator."""
from math import log2
from statistics import mean

from dataset import matches


def ratio(numerator, denominator):
    return numerator / denominator if denominator else None


def average(values):
    return mean(values) if values else None


def discounted(grades):
    return sum((2 ** grade - 1) / log2(rank + 1) for rank, grade in enumerate(grades, 1))


def case_metrics(query, ranking, pool, eligible, rooms):
    grades = query["grades"]
    positive = bool(grades)
    result = {"positive": positive, "rejected": not ranking,
              "hard_violations": sum(room_id not in eligible for room_id in ranking)}
    if positive:
        counts = {k: sum(room_id in grades for room_id in ranking[:k]) for k in (3, 5)}
        result.update(top1=int(bool(ranking) and ranking[0] in grades),
                      hit3=int(bool(counts[3])), hit5=int(bool(counts[5])),
                      recall3=counts[3] / len(grades), recall5=counts[5] / len(grades),
                      precision3=counts[3] / 3, precision5=counts[5] / 5,
                      mrr=next((1 / i for i, rid in enumerate(ranking, 1) if rid in grades), 0),
                      ndcg5=discounted([grades.get(rid, 0) for rid in ranking[:5]]) /
                      discounted(sorted(grades.values(), reverse=True)[:5]),
                      candidate_recall10=sum(rid in grades for rid in set(pool[:10])) / len(grades))
    constrained = ranking[:5] if query["mandatory"] and query["in_domain"] else ()
    result["mandatory_examined"] = len(constrained)
    result["mandatory_violations"] = sum(
        rid not in rooms or not all(matches(rooms[rid], c) for c in query["mandatory"])
        for rid in constrained
    )
    return result


def summarize(records):
    positives = [metrics for q, metrics in records if metrics["positive"]]
    negatives = [metrics for q, metrics in records if not metrics["positive"]]
    no_matching = [metrics for q, metrics in records if q["category"] == "no_matching"]
    ood = [metrics for q, metrics in records if q["category"] == "out_of_domain"]
    observed = sum(metrics["mandatory_examined"] for q, metrics in records)
    violations = sum(metrics["mandatory_violations"] for q, metrics in records)
    return {
        "queries": len(records), "positive": len(positives), "negative": len(negatives),
        **{key: average([metrics[key] for metrics in positives]) for key in (
            "top1", "hit3", "hit5", "recall3", "recall5", "precision3", "precision5", "mrr", "ndcg5", "candidate_recall10")},
        "no_match_rejection": ratio(sum(metrics["rejected"] for metrics in no_matching), len(no_matching)),
        "out_of_domain_rejection": ratio(sum(metrics["rejected"] for metrics in ood), len(ood)),
        "false_positive_rate": ratio(sum(not metrics["rejected"] for metrics in negatives), len(negatives)),
        "false_empty_rate": ratio(sum(metrics["rejected"] for metrics in positives), len(positives)),
        "mandatory_violation_rate_at5": ratio(violations, observed),
        "mandatory_examined_at5": observed, "mandatory_violations_at5": violations,
        "hard_filter_violations": sum(metrics["hard_violations"] for q, metrics in records),
    }
