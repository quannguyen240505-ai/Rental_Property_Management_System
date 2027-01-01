"""CPU-only warm latency profiles. Run each thread count in its own process."""
import argparse
from collections import defaultdict
import json
import os
import random
from statistics import mean
import subprocess
from time import perf_counter_ns

from dataset import SEED, fingerprint, hard_eligible, load
from models import cross_documents, elapsed_ms, environment, index_rooms, load_models, predict
from retrieval import CE_K, fuse, keyword, rerank, semantic
from run_benchmark import dump, output_directory

BATCHES = (1, 5, 10)
WARMUP = 3


def quantile(values, p):
    values = sorted(values)
    position = (len(values) - 1) * p
    lower = int(position)
    fraction = position - lower
    return values[lower] + fraction * (values[min(lower + 1, len(values) - 1)] - values[lower])


def summarize(values):
    return {"count": len(values), "mean_ms": mean(values), "p50_ms": quantile(values, 0.5),
            "p95_ms": quantile(values, 0.95), "p99_ms": quantile(values, 0.99), "max_ms": max(values)}


def process_snapshot():
    if os.name != "nt":
        return []
    command = ("Get-Process java,python,node,mysqld,ollama,chrome,msedge -ErrorAction SilentlyContinue | "
               "Select-Object ProcessName,Id,CPU | ConvertTo-Json -Compress")
    try:
        value = json.loads(subprocess.check_output(["powershell.exe", "-NoProfile", "-Command", command],
                                                   encoding="utf-8", timeout=10))
        return value if isinstance(value, list) else [value]
    except (OSError, subprocess.SubprocessError, ValueError):
        return []


def peak_mib():
    if os.name != "nt":
        return None
    try:
        workset = subprocess.check_output(["powershell.exe", "-NoProfile", "-Command",
                                           f"(Get-Process -Id {os.getpid()}).PeakWorkingSet64"],
                                          encoding="utf-8", timeout=10)
        return int(workset.strip()) / 1048576
    except (OSError, subprocess.SubprocessError, ValueError):
        return None


def pipeline(embedder, ce, query, rooms, vectors, docs, batch):
    total = perf_counter_ns()
    eligible = [room for room in rooms if hard_eligible(room, {})]
    start = perf_counter_ns()
    keywords = keyword(query, eligible)
    keyword_ms = elapsed_ms(start)

    start = perf_counter_ns()
    q_vector = embedder.embed(query, "query")
    embedding_ms = elapsed_ms(start)

    start = perf_counter_ns()
    semantics = semantic(q_vector, eligible, vectors)
    cosine_ms = elapsed_ms(start)

    start = perf_counter_ns()
    merged = fuse(keywords, semantics)
    rrf_ms = elapsed_ms(start)
    pairs = [(query, docs[row["id"]]) for row in merged[:CE_K]]
    start = perf_counter_ns()
    logits = predict(ce, pairs, batch)
    inference_ms = elapsed_ms(start) if pairs else 0.0
    rerank(merged, logits)
    return {"e5_query": embedding_ms, "keyword_rank": keyword_ms, "exact_cosine": cosine_ms,
            "rrf": rrf_ms, "ce_pipeline": inference_ms, "total_offline_pipeline_D": elapsed_ms(total),
            "actual_candidates": len(pairs)}


def run(threads, samples, output):
    if samples < 30:
        raise ValueError("Use at least 30 samples per batch and thread configuration")
    rooms, queries, _ = load()
    target = output_directory(output)
    raw = json.loads((target / "raw_rankings.json").read_text(encoding="utf-8"))
    if raw["fixture_sha256"] != fingerprint():
        raise ValueError("Fixture differs from the one used for inference")
    before = process_snapshot()
    model, ce, loading = load_models(threads)
    vectors = index_rooms(model, [r for r in rooms if hard_eligible(r, {})])
    docs = cross_documents(rooms)
    query_texts = {q["id"]: q["text"] for q in queries}
    pool = [(query_texts[qid], docs[row["id"]])
            for qid, case in raw["runs"].items() for row in case["raw"]["hybrid"][:CE_K]]
    rng = random.Random(SEED)
    inputs = list(query_texts.values())
    rng.shuffle(inputs)
    pair_samples = [rng.sample(pool, max(BATCHES)) for _ in range(samples + WARMUP)]
    profiles = []
    for batch in BATCHES:
        rows, ce_samples = [], []
        for i in range(samples + WARMUP):
            pairs = pair_samples[i][:batch]
            start = perf_counter_ns()
            if len(predict(ce, pairs, batch)) != batch:
                raise ValueError("Incorrect Cross-Encoder batch output")
            ce_ms = elapsed_ms(start)
            profile = pipeline(model, ce, inputs[i % len(inputs)], rooms, vectors, docs, batch)
            if i >= WARMUP:
                ce_samples.append(ce_ms)
                rows.append(profile)
        measured = defaultdict(list)
        for row in rows:
            for stage, latency in row.items():
                if stage != "actual_candidates":
                    measured[stage].append(latency)
        measured["ce_exact_batch"] = ce_samples
        profiles.append({"batch": batch, "per_stage": {step: summarize(values) for step, values in measured.items()},
                         "raw_samples_ms": dict(measured), "actual_pipeline_candidates": [row["actual_candidates"] for row in rows]})
        print(f"threads={threads} batch={batch} CE P95={quantile(ce_samples, .95):.2f} ms "
              f"total P95={quantile(measured['total_offline_pipeline_D'], .95):.2f} ms", flush=True)
    dump(target / f"latency_{threads}_threads.json", {
        "environment": environment(threads), "fixture_sha256": fingerprint(),
        "samples_per_configuration": samples, "warmup_per_configuration": WARMUP,
        "model_loading_ms_single_process": loading, "peak_working_set_mib_whole_process": peak_mib(),
        "background_processes_start": before, "background_processes_finish": process_snapshot(),
        "profiles": profiles,
    })


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True)
    parser.add_argument("--threads", required=True, type=int, choices=(2, 4, 10))
    parser.add_argument("--samples", type=int, default=30)
    args = parser.parse_args()
    run(args.threads, args.samples, args.output)
