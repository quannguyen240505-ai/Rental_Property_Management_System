"""Build and score alternatives without changing the Phase 3 RRF implementation."""
from collections import Counter, defaultdict
from dataclasses import dataclass, replace
import hashlib

from common import VIEWS
from bm25 import Corpus
from dataset import hard_eligible, matches
from gates import apply
from metrics import case_metrics, summarize
from retrieval import fuse, keyword

UNGATED = {
    "A_keyword": ("keyword", None), "B_e5": ("e5", None), "C_rrf": ("current", None),
    "F_bm25": ("bm25_only", None), "G_e5_bm25": ("bm25", None), "H_e5_bm25f": ("bm25f", None),
}
FAMILIES = {
    "I_coverage": ("current", "coverage"), "J_dense": ("current", "strict_dense"),
    "OR_keyword_dense": ("current", "keyword_or_dense"),
    "Combined_current": ("current", "combined"),
    "K_bm25": ("bm25", "combined"), "K_bm25f": ("bm25f", "combined"),
}


@dataclass
class Case:
    query: dict
    eligible: tuple
    eligible_set: frozenset
    dense: dict
    dense_order: tuple
    keywords: dict
    evidence: dict
    available: bool = True


def dense_sorted(dense):
    return tuple({"id": rid, "score": score} for rid, score in
                 sorted(dense.items(), key=lambda row: (-row[1], row[0])))


def prepare(lease, room_index, query, raw, view):
    eligible = tuple(raw["views"][view]["eligible_ids"])
    dense = {rid: raw["all_raw_eligible_scores"][rid]["normalized"] for rid in eligible}
    text = query["text"]
    query_parts = lease.query(text)
    return Case(query, eligible, frozenset(eligible), dense, dense_sorted(dense),
                {"keyword": keyword(text, [room_index[rid] for rid in eligible]),
                 "bm25": lease.rank(text, eligible, query_parts=query_parts),
                 "bm25f": lease.rank(text, eligible, field_aware=True, query_parts=query_parts)},
                {rid: lease.evidence(query_parts, rid) for rid in eligible})


def dense_candidates(dense_order, eligible_count, baseline, threshold):
    if eligible_count > baseline["semantic_limit"]:
        return []
    return [row for row in dense_order[:baseline["semantic_k"]] if row["score"] >= threshold]


def rank(case, base, protocol, *, semantic_threshold=None):
    baseline = protocol["baseline"]
    if semantic_threshold is None:
        semantic_threshold = baseline["semantic_threshold"]
    if base == "keyword":
        return case.keywords["keyword"]
    if base == "bm25_only":
        return case.keywords["bm25"]
    sem = dense_candidates(case.dense_order, len(case.eligible), baseline, semantic_threshold)
    if base == "e5":
        return sem
    lexical = "keyword" if base == "current" else base
    return fuse(case.keywords[lexical], sem)


def apply_gate(case, spec, protocol, ranking=None):
    if ranking is None:
        ranking = rank(case, spec["base"], protocol)
    return apply(ranking, case.eligible_set, case.dense, case.evidence, spec, protocol["combined"],
                 available=case.available)


def state_simulation(case, scenario):
    if scenario == "ai_unavailable":
        dense = {}
    elif scenario == "partial_index":
        dense = {rid: value for rid, value in case.dense.items()
                 if hashlib.sha256(f"{case.query['id']}/{rid}".encode()).digest()[0] % 3 != 0}
    else:
        raise ValueError(scenario)
    return replace(case, dense=dense, dense_order=dense_sorted(dense), available=scenario != "ai_unavailable")


def spec_grid(protocol, family):
    base, rule = FAMILIES[family]
    threshold_values = protocol["semantic_thresholds"] if rule != "coverage" else (0.905,)
    coverage_values = protocol["coverage_thresholds"] if rule != "strict_dense" else (0.5,)
    return [{"base": base, "rule": rule, "threshold": threshold, "coverage": coverage, "exact_exception": exact}
            for threshold in threshold_values for coverage in coverage_values for exact in (False, True)]


def collect_metrics(cases, ranked, room_index, *, keep_details=False):
    buckets = defaultdict(list)
    findings = []
    for case, (rows, pool) in zip(cases, ranked, strict=True):
        query = case.query
        ids = [r["id"] for r in rows]
        metric = case_metrics(query, ids, [r["id"] for r in pool], case.eligible_set, room_index)
        buckets["overall"].append((query, metric))
        buckets[query["category"]].append((query, metric))
        if keep_details:
            codes = [room_index[rid]["code"] for rid in ids[:5]]
            metric["top5"] = codes
            metric["count"] = len(ids)
            metric["expected"] = [room_index[rid]["code"] for rid in query["relevant_room_ids"]]
            metric["category"] = query["category"]
            metric["query_id"] = query["id"]
            metric["mandatory"] = query["mandatory"]
            metric["text"] = query["text"]
            reasons = []
            if metric["hard_violations"]:
                reasons.append("hard_filter_violation")
            if metric["positive"]:
                if metric["rejected"]:
                    reasons.append("false_empty")
                elif not metric["top1"]:
                    reasons.append("incorrect_top1")
                if not metric["candidate_recall10"]:
                    reasons.append("no_relevant_in_pool_top10")
            elif ids:
                reasons.append("unexpected_results")
            if metric["mandatory_violations"]:
                reasons.append("mandatory_constraint_violation_in_top5")
            if reasons:
                metric["reasons"] = reasons
                metric["observed_top5"] = [
                    {"code": room_index[rid]["code"], "grade": query["grades"].get(rid, 0),
                     "normalized_dense": case.dense.get(rid),
                     "coverage": case.evidence[rid].coverage, "meaningful_hits": case.evidence[rid].matched,
                     "place_only": bool(case.evidence[rid].place_only),
                     "violated": [condition for condition in query["mandatory"] if not matches(room_index[rid], condition)]}
                    for rid in ids[:5]
                ]
                findings.append(metric)
    return {key: summarize(records) for key, records in buckets.items()}, findings


def gate_rows(cases, spec, protocol, pool=None):
    if pool is None:
        pool = [rank(case, spec["base"], protocol) for case in cases]
    details = {"states": Counter(), "rejected": Counter(), "exact_bypass": 0}
    results = []
    for case, upstream in zip(cases, pool, strict=True):
        rows, info = apply_gate(case, spec, protocol, upstream)
        results.append((rows, upstream))
        for key in ("states", "rejected"):
            details[key].update(info[key])
        details["exact_bypass"] += info["exact_bypass"]
    return results, details


def hits_lost(cases, base, candidate):
    return [c.query["id"] for c, old, new in zip(cases, base, candidate, strict=True)
            if c.query["category"] == "exact_keyword" and old and old[0]["id"] in c.query["grades"]
            and (not new or new[0]["id"] not in c.query["grades"])]


def quality_guards(metrics, base, lost, config, gate=True):
    m = metrics["overall"]
    b = base["overall"]
    checks = {
        "top1": m["top1"] >= b["top1"] - config["max_top1_loss"],
        "ndcg5": m["ndcg5"] >= b["ndcg5"] - config["max_ndcg5_loss"],
        "false_empty": m["false_empty_rate"] <= config["max_false_empty"],
        "established_exact_hits": not lost,
        "hard_filters": m["hard_filter_violations"] == 0,
    }
    if gate:
        for item in ("no_match_rejection", "out_of_domain_rejection"):
            checks[item] = m[item] >= b[item] + config["min_rejection_gain_each"]
    return checks


def selection_order(metrics, exact_exception):
    m = metrics["overall"]
    no_match, ood = m["no_match_rejection"], m["out_of_domain_rejection"]
    return (min(no_match, ood), (no_match + ood) / 2, m["top1"], m["ndcg5"],
            -m["false_empty_rate"], exact_exception)


def choose(cases, protocol, room_index):
    caches = {base: [rank(case, base, protocol) for case in cases]
              for base in {base for base, _ in (*UNGATED.values(), *FAMILIES.values())}}
    baseline, _ = collect_metrics(cases, [(r, r) for r in caches["current"]], room_index)
    store = {}
    selected = {}
    for family, (lexical, _) in FAMILIES.items():
        options = []
        for spec in spec_grid(protocol, family):
            rows, states = gate_rows(cases, spec, protocol, caches[lexical])
            metrics, _ = collect_metrics(cases, rows, room_index)
            lost = hits_lost(cases, caches["current"], [r for r, _ in rows])
            guards = quality_guards(metrics, baseline, lost, protocol["calibration"])
            bits = {"spec": spec, "metrics": metrics["overall"], "states": states,
                    "exact_losses": lost, "guards": guards, "qualified": all(guards.values())}
            options.append(bits)
        valid = [item for item in options if item["qualified"]]
        # If no gate qualifies, show the best quality-preserving diagnostic. It cannot become deployable.
        diagnostic = [item for item in options if all(item["guards"][k] for k in
                       ("top1", "ndcg5", "false_empty", "established_exact_hits", "hard_filters"))]
        order = lambda item: selection_order({"overall": item["metrics"]}, item["spec"]["exact_exception"])
        chosen = max(valid or diagnostic or options, key=order)
        selected[family] = chosen
        store[family] = options

    def lex_order(method):
        base, _ = UNGATED[method]
        metrics, _ = collect_metrics(cases, [(r, r) for r in caches[base]], room_index)
        m = metrics["overall"]
        return (m["ndcg5"], m["top1"], min(m["no_match_rejection"], m["out_of_domain_rejection"]), method)

    primary_bm25 = max(("G_e5_bm25", "H_e5_bm25f"), key=lex_order)
    qualified_names = [name for name, chosen in selected.items() if chosen["qualified"]]
    pool = qualified_names or list(selected)
    primary_gate = max(pool, key=lambda name: selection_order({"overall": selected[name]["metrics"]},
                      selected[name]["spec"]["exact_exception"]))
    return selected, store, primary_bm25, primary_gate
