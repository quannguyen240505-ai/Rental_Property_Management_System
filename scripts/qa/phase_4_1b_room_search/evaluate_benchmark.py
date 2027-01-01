"""Evaluate the locked 4.1B configuration and run single-variable ablations."""
import argparse
from pathlib import Path

from bm25 import Corpus
from collect_dense import validate_cache
from common import VIEWS, check_lock, cohorts, file_sha, object_sha, out_path, read, write_json
from dataset import hard_eligible
from experiment import (
    UNGATED, collect_metrics, gate_rows, hits_lost, prepare, quality_guards, rank, state_simulation,
)
from latency_benchmark import measure


def baseline_parity(cases, protocol, prior, view):
    for case in cases:
        trace = prior["runs"][case.query["id"]][view]
        for base, prior_name in (("keyword", "keyword"), ("current", "hybrid")):
            actual = rank(case, base, protocol)
            old = trace[prior_name]
            if (len(actual) != len(old) or any(
                    n["id"] != o["id"] or n["exact"] != o["exact"] or abs(n["score"] - o["score"]) > 1e-12
                    for n, o in zip(actual, old))):
                raise ValueError(f"Phase 4.1A parity drift at {case.query['id']}/{view}/{base}")


def subgroup(cases, method, base, spec, protocol, index):
    pool = [rank(case, base, protocol) for case in cases]
    if spec:
        ranked, states = gate_rows(cases, spec, protocol, pool)
    else:
        ranked, states = [(row, row) for row in pool], None
    metrics, findings = collect_metrics(cases, ranked, index, keep_details=True)
    return metrics, findings, states, [row for row, _ in ranked]


def sweep(cases, protocol, index):
    rows = []
    for threshold in protocol["semantic_thresholds"]:
        variants = {}
        for name in ("B_e5", "C_rrf", "G_e5_bm25", "H_e5_bm25f"):
            base, _ = UNGATED[name]
            ranks = [rank(case, base, protocol, semantic_threshold=threshold) for case in cases]
            metrics, _ = collect_metrics(cases, [(r, r) for r in ranks], index)
            variants[name] = metrics
        rows.append({"normalized": threshold, "raw_cosine_equivalent": 2 * threshold - 1, "methods": variants})
    return rows


def ablations(cases, corpus, index):
    output = {}
    for label, field_aware in (("BM25", False), ("BM25F", True)):
        for stream in ("nfc", "folded", "blend"):
            rows = [corpus.rank(c.query["text"], c.eligible, field_aware=field_aware, stream=stream)
                    for c in cases]
            output[f"{label}_{stream}"], _ = collect_metrics(cases, [(r, r) for r in rows], index)
    return output


def comparative_status(results, selected, protocol):
    primary_bm25 = selected["primary_bm25"]
    primary_gate = selected["primary_gate"]
    sample_names = ("held_out", "confirmation")
    checks = {}
    for label in sample_names:
        raw = results[label]["raw"]
        base = raw["C_rrf"]
        checks[label] = {}
        for name, is_gate in ((primary_bm25, False), (primary_gate, True)):
            row = raw[name]
            guards = quality_guards(row["metrics"], base["metrics"], row["exact_losses_vs_C"], protocol["confirmation"], gate=is_gate)
            m = row["metrics"]["overall"]
            b = base["metrics"]["overall"]
            checks[label][name] = {"guards": guards, "ranking_gain": m["top1"] > b["top1"] or m["ndcg5"] > b["ndcg5"]}
    bm25_ok = all(all(checks[label][primary_bm25]["guards"].values()) for label in sample_names) and any(
        checks[label][primary_bm25]["ranking_gain"] for label in sample_names)
    gate_ok = selected["primary_gate_qualified_on_calibration"] and all(
        all(checks[label][primary_gate]["guards"].values()) for label in sample_names)
    return {"bm25": "CONDITIONAL GO" if bm25_ok else "NO-GO",
            "relevance_gate": "CONDITIONAL GO" if gate_ok else "NO-GO",
            "primary_bm25": primary_bm25, "primary_gate": primary_gate, "checks": checks}


def execute(path, prior_file):
    out = out_path(path)
    locked = check_lock(out)
    protocol = locked["protocol"]
    prior = read(prior_file)
    config_file = out / "configuration_lock.json"
    decision_lock = read(config_file)
    if (file_sha(prior_file) != locked["prior_raw_sha256"]
            or decision_lock["dense_main_sha256"] != file_sha(out / "dense_main.json")
            or decision_lock["protocol_sha256"] != object_sha(protocol)
            or decision_lock["fixture_sha256"] != locked["fixture_sha256"]):
        raise ValueError("Evaluation inputs changed after selection")
    data = cohorts()
    main = read(out / "dense_main.json")
    extra = read(out / "dense_confirmation.json")
    if extra["configuration_lock_sha256"] != file_sha(config_file):
        raise ValueError("Confirmation inference must follow the frozen calibration configuration")
    validate_cache(main, locked, {"main": data["main"]})
    validate_cache(extra, locked, {name: data[name] for name in ("confirmation", "collision")})
    cached = {**main["cohorts"], **extra["cohorts"]}
    methods = {**UNGATED, **{label: (selected["spec"]["base"], selected["spec"])
                            for label, selected in decision_lock["family_selection"].items()}}
    all_results, thresholds, lexical, state_trials, latencies = {}, {}, {}, {}, {}
    errors, probes, parity_count = [], {}, 0

    for cohort, (rooms, queries) in data.items():
        index = {r["id"]: r for r in rooms}
        corpus = Corpus([r for r in rooms if hard_eligible(r, {})], protocol["bm25"])
        source = cached[cohort]["queries"]
        groups = (("calibration", "held_out") if cohort == "main" else (cohort,))
        for label in groups:
            all_results[label], thresholds[label], lexical[label] = {}, {}, {}
            for view in VIEWS:
                cases = [prepare(corpus, index, q, source[q["id"]], view) for q in queries
                         if cohort != "main" or q["split"] == label]
                if cohort == "main":
                    baseline_parity(cases, protocol, prior, view)
                    parity_count += len(cases)
                current = [rank(case, "current", protocol) for case in cases]
                group = all_results[label][view] = {}
                for method, (base, spec) in methods.items():
                    metrics, findings, states, ranking = subgroup(cases, method, base, spec, protocol, index)
                    group[method] = {"metrics": metrics, "exact_losses_vs_C": hits_lost(cases, current, ranking)}
                    if states is not None:
                        group[method]["gate_accounting"] = states
                    errors.extend(dict(row, split=label, view=view, method=method) for row in findings)
                    if label == "collision":
                        probes.setdefault(view, {})[method] = {
                            case.query["id"]: [{"code": index[rid]["code"], "coverage": case.evidence[rid].coverage,
                                                "exact": item.get("exact", False),
                                                "place_only": case.evidence[rid].place_only, "dense": case.dense.get(rid)}
                                               for item in ranked for rid in (item["id"],)]
                            for case, ranked in zip(cases, ranking, strict=True)}
                thresholds[label][view] = sweep(cases, protocol, index)
                lexical[label][view] = ablations(cases, corpus, index)
                if label == "held_out":
                    latencies[view] = measure(corpus, index, cases, source, view, methods, protocol)
                if label in {"held_out", "confirmation"} and view == "raw":
                    state_trials[label] = {}
                    for scenario in ("partial_index", "ai_unavailable"):
                        simulated = [state_simulation(case, scenario) for case in cases]
                        tested = ("C_rrf", "I_coverage", "J_dense", "OR_keyword_dense",
                                  "Combined_current", "K_bm25", "K_bm25f")
                        state_trials[label][scenario] = {}
                        for key in tested:
                            metrics, _, totals, _ = subgroup(simulated, key, *methods[key], protocol, index)
                            state_trials[label][scenario][key] = {"metrics": metrics, "gate_accounting": totals}
                print(label, view, "queries", len(cases), flush=True)

    if parity_count != 200 or any(m["metrics"]["overall"]["hard_filter_violations"] for split in all_results.values()
                                 for view in split.values() for m in view.values()):
        raise ValueError("Insufficient baseline parity or a hard-filter violation")
    final = comparative_status(all_results, decision_lock, protocol)
    write_json(out / "results.json", {"fixture_sha256": locked["fixture_sha256"], "configuration_lock_sha256": file_sha(config_file),
         "phase_4_1a_parity": {"keyword_and_rrf_views": parity_count, "semantic": main["prior_parity"]},
         "decisions": final, "results": all_results, "lexical_stream_ablations": lexical,
         "simulated_dense_states": state_trials})
    write_json(out / "threshold_comparison.json", thresholds)
    write_json(out / "failed_queries.json", errors)
    write_json(out / "passport_collision.json", {"queries": data["collision"][1], "methods": probes})
    write_json(out / "latency.json", {"measurement": "paired composed milliseconds (E5/cosine measured per query plus a warmed local lexical/gate stage), excludes DB/HTTP/hop latency and index build",
                                     "e5_environment": main["environment"], "views": latencies})
    print("Final decisions", {k: final[k] for k in ("bm25", "relevance_gate", "primary_bm25", "primary_gate")})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True)
    parser.add_argument("--prior", required=True, type=Path)
    args = parser.parse_args()
    execute(args.output, args.prior)
