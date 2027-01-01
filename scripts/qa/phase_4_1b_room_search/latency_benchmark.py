"""Warm lexical/gate CPU measurements plus paired, already-measured E5/cosine stages."""
import math
import random
from statistics import mean
from time import perf_counter_ns

from dataset import hard_eligible
from experiment import dense_candidates, dense_sorted
from gates import apply
from retrieval import fuse, keyword


def micros(start):
    return (perf_counter_ns() - start) / 1e6


def describe(values):
    ordered = sorted(values)

    def percentile(q):
        i = (len(ordered) - 1) * q
        low, high = math.floor(i), math.ceil(i)
        return ordered[low] + (ordered[high] - ordered[low]) * (i - low)

    return {"n": len(ordered), "mean_ms": mean(ordered), "p50_ms": percentile(.50),
            "p95_ms": percentile(.95), "max_ms": ordered[-1]}


def measure(corpus, room_index, cases, cache, view, methods, protocol):
    order = list(cases)
    random.Random(protocol["seed"]).shuffle(order)
    results = {name: {"rank_gate": [], "e5_plus_cosine": [], "composed_offline": []} for name in methods}
    # Every held-out query supplies one distinct measurement per method and view.
    for i, case in enumerate(order[:4] + order):
        raw = cache[case.query["id"]]
        evaluation_order = list(methods)
        random.Random(protocol["seed"] + i).shuffle(evaluation_order)
        for name in evaluation_order:
            base, spec = methods[name]
            start = perf_counter_ns()
            eligible = [rid for rid, room in room_index.items() if hard_eligible(room, raw["views"][view]["structured_filters"])]
            text = case.query["text"]
            if base in {"keyword", "current"}:
                lex = keyword(text, [room_index[rid] for rid in eligible])
            elif base in {"bm25", "bm25f", "bm25_only"}:
                lex = corpus.rank(text, eligible, field_aware=base == "bm25f")
            else:
                lex = []
            uses_dense = base not in {"keyword", "bm25_only"}
            if uses_dense:
                base_config = protocol["baseline"]
                ranking = dense_candidates(dense_sorted(case.dense), len(eligible), base_config, base_config["semantic_threshold"])
                if base != "e5":
                    ranking = fuse(lex, ranking)
            else:
                ranking = lex
            if spec:
                qparts = corpus.query(text)
                evidence = {row["id"]: corpus.evidence(qparts, row["id"]) for row in ranking}
                apply(ranking, frozenset(eligible), case.dense, evidence, spec, protocol["combined"])
            compute = micros(start)
            inference = raw["embedding_ms"] + raw["views"][view]["cosine_ms"] if uses_dense else 0.0
            if i >= 4:
                results[name]["rank_gate"].append(compute)
                results[name]["e5_plus_cosine"].append(inference)
                results[name]["composed_offline"].append(inference + compute)
    return {method: {"stages": {stage: describe(samples) for stage, samples in values.items()},
                     "raw_ms": values} for method, values in results.items()}
