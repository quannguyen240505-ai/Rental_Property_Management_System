"""Summarize frozen Phase 4 labels for rankings exported by the Java Phase 5 test."""
import argparse
from collections import defaultdict
import hashlib
import json
from pathlib import Path
import sys

QA = Path(__file__).resolve().parent
sys.path.insert(0, str(QA / "phase_4_1_room_search"))
from dataset import fingerprint, load, label
from metrics import case_metrics, summarize


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def finish(output):
    output = Path(output).resolve()
    cached = read(output.parent / "Phase_4_1B_Benchmark" / "dense_main.json")
    independent = read(output.parent / "Phase_4_1B_Benchmark" / "dense_confirmation.json")
    extra_path = QA / "phase_4_1b_room_search" / "fixtures" / "confirmation_queries.json"
    extra_hash = hashlib.sha256(extra_path.read_bytes().replace(b"\r\n", b"\n")).hexdigest()
    if (cached["fixture_sha256"]["phase_4_1a"] != fingerprint()
            or independent["fixture_sha256"] != cached["fixture_sha256"]
            or independent["fixture_sha256"]["phase_4_1b"]["confirmation_queries.json"] != extra_hash):
        raise ValueError("Frozen labels or dense input changed")
    rooms, base, _ = load()
    indexed = {room["id"]: room for room in rooms}
    confirmation = read(extra_path)
    for query in confirmation:
        expected = {rid: grade for rid, room in indexed.items() if (grade := label(room, query))}
        if expected != query["grades"]:
            raise ValueError(f"Invalid frozen confirmation label for {query['id']}")
    definitions = {query["id"]: query for query in base + confirmation}
    cases = read(output / "phase5_java_rankings.json")
    actual = {(case["query_id"], case["view"]) for case in cases}
    expected = {(qid, view) for qid in definitions for view in ("raw", "oracle")}
    if len(cases) != len(expected) or actual != expected:
        raise ValueError("Missing or duplicate Java benchmark ranking")
    groups, issues, modes = defaultdict(list), [], defaultdict(int)
    for item in cases:
        query = definitions[item["query_id"]]
        split, view = item["split"], item["view"]
        modes[split, view, item["search_mode"]] += 1
        details = {}
        for phase in ("phase3", "phase5"):
            order = item[phase]
            metric = case_metrics(query, order, order[:10], set(item[phase + "_eligible"]), indexed)
            for category in ("overall", query["category"]):
                groups[split, view, phase, category].append((query, metric))
            reasons = []
            if metric["hard_violations"]:
                reasons.append("hard_filter_violation")
            if metric["positive"] and not metric["top1"]:
                reasons.append("false_empty" if metric["rejected"] else "incorrect_top1")
            if not metric["positive"] and not metric["rejected"]:
                reasons.append("unexpected_results")
            if metric["mandatory_violations"]:
                reasons.append("mandatory_violation")
            if reasons:
                details[phase] = {"reasons": reasons, "top5_codes": [indexed[r]["code"] for r in order[:5]],
                                  "mandatory_violations_top5": metric["mandatory_violations"]}
        if details:
            issues.append({"id": query["id"], "text": query["text"], "split": split, "view": view,
                           "expected_codes": [indexed[r]["code"] for r in query["relevant_room_ids"]],
                           "recognized_amenities": item["recognized_amenities"], "phases": details})
    result = {}
    for (split, view, phase, category), entries in groups.items():
        metrics = summarize(entries)
        if metrics["hard_filter_violations"]:
            raise ValueError(f"{phase} violated a hard filter")
        result.setdefault(split, {}).setdefault(view, {}).setdefault(phase, {})[category] = metrics
    files = {"comparison.json": result, "failed_queries.json": issues,
             "search_modes.json": [{"split": s, "view": v, "mode": m, "count": n} for (s, v, m), n in modes.items()]}
    for name, value in files.items():
        (output / name).write_text(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + "\n", encoding="utf-8")
    for split, views in result.items():
        for view, methods in views.items():
            print(split, view, {phase: {k: round(m["overall"][k], 4) for k in
                  ("top1", "recall5", "no_match_rejection", "out_of_domain_rejection",
                   "false_empty_rate", "mandatory_violation_rate_at5")}
                  for phase, m in methods.items()})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True)
    finish(parser.parse_args().output)
