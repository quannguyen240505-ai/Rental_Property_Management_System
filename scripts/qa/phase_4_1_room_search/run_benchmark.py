"""Collect offline E5 and Cross-Encoder results for the frozen Phase 4.1 dataset."""
import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
from time import perf_counter_ns

from dataset import fingerprint, hard_eligible, load, structured_filters
from models import ROOT, cross_documents, elapsed_ms, environment, index_rooms, load_models, predict
from retrieval import (CE_K, K, KEYWORD_WEIGHT, SEMANTIC_LIMIT, SEMANTIC_WEIGHT, THRESHOLD, TOP_K,
                       fuse, keyword, rerank, semantic)


def output_directory(path):
    target = Path(path).resolve()
    if target == ROOT or ROOT in target.parents:
        raise ValueError("Write benchmark outputs outside the Git repository")
    target.mkdir(parents=True, exist_ok=True)
    return target


def dump(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2, allow_nan=False) + "\n", encoding="utf-8")


def collect(threads, output):
    rooms, queries, split = load()
    hashes = fingerprint()
    target = output_directory(output)
    embedder, ce, loading = load_models(threads)
    indexed = index_rooms(embedder, [r for r in rooms if hard_eligible(r, {})])
    docs = cross_documents(rooms)
    embedder.embed("phòng trọ", "query")
    predict(ce, [("phòng trọ", next(iter(docs.values())))], 1)
    runs = {}
    for i, q in enumerate(queries, 1):
        start = perf_counter_ns()
        vector = embedder.embed(q["text"], "query")
        query_ms = elapsed_ms(start)
        logits = {}
        runs[q["id"]] = {}
        for view in ("raw", "oracle"):
            filters = structured_filters(q, view)
            eligible = [r for r in rooms if hard_eligible(r, filters)]
            key = keyword(q["text"], eligible)
            sem = semantic(vector, eligible, indexed)
            hybrid = fuse(key, sem)
            candidates = hybrid[:CE_K]
            unseen = [candidate["id"] for candidate in candidates if candidate["id"] not in logits]
            scores = predict(ce, [(q["text"], docs[rid]) for rid in unseen], CE_K)
            logits.update(zip(unseen, scores, strict=True))
            reranked = rerank(hybrid, [logits[row["id"]] for row in candidates])
            runs[q["id"]][view] = {
                "hard_filters": filters, "eligible_ids": [r["id"] for r in eligible],
                "keyword": key, "semantic": sem, "hybrid": hybrid, "reranked": reranked,
                "e5_query_ms": query_ms,
            }
        if i % 10 == 0:
            print(f"Scored {i}/{len(queries)} queries", flush=True)
    dump(target / "raw_rankings.json", {
        "started_configuration": environment(threads), "collected_utc": datetime.now(timezone.utc).isoformat(),
        "fixture_sha256": hashes, "split": split, "model_load_ms": loading,
        "config": {"semantic_threshold": THRESHOLD, "semantic_eligible_limit": SEMANTIC_LIMIT,
                   "semantic_top_k": TOP_K, "rrf_k": K, "semantic_weight": SEMANTIC_WEIGHT,
                   "keyword_weight": KEYWORD_WEIGHT, "ce_top_k": CE_K}, "runs": runs,
    })
    print("Saved", target / "raw_rankings.json")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True)
    parser.add_argument("--threads", default=10, type=int, choices=(2, 4, 10))
    args = parser.parse_args()
    collect(args.threads, args.output)
