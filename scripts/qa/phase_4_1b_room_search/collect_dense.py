"""Collect all pre-threshold E5 cosine scores. Never load the Cross-Encoder."""
import argparse
from datetime import datetime, timezone
from pathlib import Path
from time import perf_counter_ns
import sys

from common import (E5_ID, E5_REVISION, ROOT, VIEWS, check_lock, cohorts, eligibility_filters, file_sha,
                    freeze, object_sha, out_path, read, write_json)
from dataset import hard_eligible
from models import cache_snapshot, configure, elapsed_ms, environment


def raw_dot(left, right):
    value = 0.0
    for a, b in zip(left, right, strict=True):
        value += a * b
    return value


def normalized(raw):
    return (1 + max(-1, min(1, raw))) / 2


def passage(room):
    return tuple(room[field] for field in ("title", "property_name", "address", "code", "description"))


def load_e5(threads):
    configure(threads)
    from sentence_transformers import SentenceTransformer
    sys.path.insert(0, str(ROOT / "embedding-worker"))
    from embedding import Embedder, MAX_TOKENS, MODEL_REVISION
    if MODEL_REVISION != E5_REVISION:
        raise ValueError("Production worker uses a different E5 revision")
    started = perf_counter_ns()
    model = SentenceTransformer(str(cache_snapshot(E5_ID, E5_REVISION)), device="cpu",
                                local_files_only=True, trust_remote_code=False,
                                model_kwargs={"use_safetensors": True})
    model.max_seq_length = MAX_TOKENS
    return Embedder(model), elapsed_ms(started)


def dense_cache(cohorts_to_score, model):
    vectors = {}
    for name, (rooms, _) in cohorts_to_score.items():
        for room in rooms:
            if hard_eligible(room, {}):
                key = room["id"], passage(room)
                if key not in vectors:
                    vectors[key] = model.embed_room_passage(*key[1])
    model.embed("phòng có gác và WC riêng", "query")
    model.embed("phòng trọ ở Quy Nhơn", "query")
    collected = {}
    for name, (rooms, queries) in cohorts_to_score.items():
        room_vectors = {r["id"]: vectors[r["id"], passage(r)] for r in rooms if hard_eligible(r, {})}
        qrows = {}
        for q in queries:
            started = perf_counter_ns()
            embedded = model.embed(q["text"], "query")
            embedding_ms = elapsed_ms(started)
            views = {}
            full = {}
            for view in VIEWS:
                filters = eligibility_filters(q, view)
                eligible = [r["id"] for r in rooms if hard_eligible(r, filters)]
                started = perf_counter_ns()
                values = {rid: raw_dot(embedded, room_vectors[rid]) for rid in eligible}
                cosine_ms = elapsed_ms(started)
                if view == "raw":
                    full = {rid: {"cosine": value, "normalized": normalized(value)} for rid, value in values.items()}
                elif any(full[rid]["cosine"] != value for rid, value in values.items()):
                    raise ValueError("Oracle changed a cosine value")
                views[view] = {"eligible_ids": eligible, "structured_filters": filters, "cosine_ms": cosine_ms}
            qrows[q["id"]] = {"text_sha256": object_sha(q["text"]), "embedding_ms": embedding_ms,
                              "all_raw_eligible_scores": full, "views": views}
        collected[name] = {"room_text_sha256": {r["id"]: object_sha(passage(r)) for r in rooms}, "queries": qrows}
        print(f"{name}: {len(qrows)} queries, {sum(len(q['all_raw_eligible_scores']) for q in qrows.values())} raw pairs", flush=True)
    return collected


def parity(old, main):
    maximum = 0.0
    inspected = 0
    for qid, views in old["runs"].items():
        new = main["queries"][qid]
        for view in VIEWS:
            ids = new["views"][view]["eligible_ids"]
            if ids != views[view]["eligible_ids"]:
                raise ValueError(f"Eligibility differs at {qid}/{view}")
            scores = new["all_raw_eligible_scores"]
            passing = sorted(((rid, scores[rid]["normalized"]) for rid in ids if scores[rid]["normalized"] >= 0.905),
                             key=lambda row: (-row[1], row[0]))[:30]
            original = views[view]["semantic"]
            if [rid for rid, _ in passing] != [row["id"] for row in original]:
                raise ValueError(f"0.905 semantic ranks differ at {qid}/{view}")
            for (_, score), row in zip(passing, original, strict=True):
                maximum = max(maximum, abs(score - row["score"]))
                inspected += 1
    if maximum > 1e-5:
        raise ValueError("E5 overlap differs from the previous scores")
    return {"views": 200, "rank_entries": inspected, "max_abs_normalized_score_delta": maximum}


def validate_cache(cache, lock, local_cohorts):
    from math import isfinite
    cfg = cache["environment"]["models"]["e5"]
    if (cache["fixture_sha256"] != lock["fixture_sha256"] or
            (cfg["id"], cfg["revision"], cfg["dimension"], cfg["version_suffix"]) != (E5_ID, E5_REVISION, 384, "room-v1")):
        raise ValueError("Dense cache fixture or model changed")
    if set(cache["cohorts"]) != set(local_cohorts):
        raise ValueError("Missing or unexpected dense cache cohort")
    for cohort, data in cache["cohorts"].items():
        rooms, queries = local_cohorts[cohort]
        if data["room_text_sha256"] != {r["id"]: object_sha(passage(r)) for r in rooms} or set(data["queries"]) != {q["id"] for q in queries}:
            raise ValueError(f"Dense room/query fixture mismatch: {cohort}")
        for q in queries:
            case = data["queries"][q["id"]]
            if case["text_sha256"] != object_sha(q["text"]):
                raise ValueError("Dense query text changed")
            dense = case["all_raw_eligible_scores"]
            for view in VIEWS:
                v = case["views"][view]
                filters = eligibility_filters(q, view)
                if v["structured_filters"] != filters or v["eligible_ids"] != [r["id"] for r in rooms if hard_eligible(r, filters)]:
                    raise ValueError(f"Dense eligibility differs at {q['id']}/{view}")
            if set(dense) != set(case["views"]["raw"]["eligible_ids"]) or any(
                    not isfinite(x["cosine"]) or abs(x["cosine"]) > 1.0001 or
                    x["normalized"] != normalized(x["cosine"]) for x in dense.values()):
                raise ValueError(f"Incomplete or malformed pre-threshold scores: {q['id']}")


def main(args):
    out = out_path(args.output)
    catalog = cohorts()
    if args.cohort == "main":
        if not args.prior:
            raise ValueError("Supply the 4.1A raw_rankings.json for parity")
        lock = freeze(out, args.prior)
        chosen = {"main": catalog["main"]}
        marker = None
    else:
        lock = check_lock(out)
        configuration = out / "configuration_lock.json"
        seen = read(configuration)
        if seen["fixture_sha256"] != lock["fixture_sha256"] or seen["protocol_sha256"] != object_sha(lock["protocol"]):
            raise ValueError("Independent confirmation requires frozen calibration settings")
        marker = file_sha(configuration)
        chosen = {name: catalog[name] for name in ("confirmation", "collision")}

    path = out / (f"dense_{args.cohort}.json")
    if path.exists():
        prev = read(path)
        validate_cache(prev, lock, chosen)
        if prev["configuration_lock_sha256"] != marker:
            raise ValueError("Dense cache was generated under a different confirmation lock")
        print(f"Verified and reused {path.name}")
        return
    model, loading = load_e5(args.threads)
    data = dense_cache(chosen, model)
    cfg = environment(args.threads)
    cfg["models"].pop("ce", None)
    cache = {"fixture_sha256": lock["fixture_sha256"], "environment": cfg, "e5_load_ms": loading,
             "collected_utc": datetime.now(timezone.utc).isoformat(), "configuration_lock_sha256": marker,
             "cohorts": data}
    if args.cohort == "main":
        cache["prior_parity"] = parity(read(args.prior), data["main"])
        print("Phase 4.1A baseline parity", cache["prior_parity"], flush=True)
    validate_cache(cache, lock, chosen)
    write_json(path, cache, once=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True)
    parser.add_argument("--prior", type=Path)
    parser.add_argument("--cohort", choices=("main", "confirmation"), required=True)
    parser.add_argument("--threads", type=int, default=4, choices=(2, 4, 10))
    main(parser.parse_args())
