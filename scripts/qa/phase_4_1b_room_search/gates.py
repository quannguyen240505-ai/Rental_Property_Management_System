"""Post-ranking evidence filters. Fusion scores never determine relevance."""
from collections import Counter


def dense_state(dense, rid, threshold, available):
    if not available:
        return "ai_unavailable"
    if rid not in dense:
        return "missing_dense"
    return "above_or_equal" if dense[rid] >= threshold else "below_threshold"


def gate_pass(rule, state, score, evidence, threshold, coverage, combined):
    strong = evidence.passes(coverage)
    if rule == "coverage":
        return strong
    if state == "ai_unavailable":
        return strong
    if rule == "strict_dense":
        return state == "above_or_equal"
    if rule == "keyword_or_dense":
        return strong or state == "above_or_equal"
    if rule == "combined":
        if state == "missing_dense":
            return evidence.passes(max(coverage, combined["missing_coverage_floor"]))
        moderate = evidence.passes(max(0.25, coverage - 0.25))
        return (state == "above_or_equal" and moderate) or (strong and score >= threshold - combined["dense_margin"])
    raise ValueError(f"Unknown gate {rule}")


def apply(ranking, eligible, dense, evidence, config, combined, *, available=True):
    result, states, rejected, exact_bypass = [], Counter(), Counter(), 0
    threshold, coverage = config["threshold"], config["coverage"]
    for row in ranking:
        rid = row["id"]
        if rid not in eligible:
            rejected["outside_hard_filters"] += 1
            continue
        state = dense_state(dense, rid, threshold, available)
        states[state] += 1
        passes = gate_pass(config["rule"], state, dense.get(rid), evidence[rid], threshold, coverage, combined)
        if passes or (row["exact"] and config["exact_exception"]):
            exact_bypass += not passes
            result.append(row)
        else:
            rejected[state] += 1
    return result, {"states": dict(states), "rejected": dict(rejected), "exact_bypass": exact_bypass}
