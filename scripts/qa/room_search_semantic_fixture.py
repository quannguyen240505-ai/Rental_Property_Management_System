"""Generate semantic rankings for the small Phase 3 QA fixture using cached E5."""
import argparse
import json
import math
import os
from pathlib import Path
from statistics import median, quantiles
import sys
from time import perf_counter

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "embedding-worker"))
os.environ["HF_HUB_OFFLINE"] = "1"
os.environ["TRANSFORMERS_OFFLINE"] = "1"

from embedding import Embedder, ROOM_MODEL_VERSION


def eligible(room, query):
    return room["rent"] <= query.get("maxRent", math.inf) and room["area"] >= query.get("minArea", 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--threshold", type=float, default=0.905)
    args = parser.parse_args()
    if not 0 <= args.threshold <= 1:
        parser.error("--threshold must be in [0, 1]")
    fixture = ROOT / "property-service/src/test/resources/room-search-benchmark.json"
    data = json.loads(fixture.read_text(encoding="utf-8"))
    model = Embedder.load()
    vectors = {
        room["code"]: model.embed_room_passage(room["title"], room["propertyName"], room["address"],
                                               room["code"], room["description"])
        for room in data["rooms"]
    }
    model.embed("phòng trọ", "query")
    samples = []
    results = []
    for query in data["queries"]:
        start = perf_counter()
        vector = model.embed(query["text"], "query")
        scores = [
            ((1 + max(-1, min(1, math.fsum(a * b for a, b in zip(vector, vectors[room["code"]]))))) / 2,
             room["code"])
            for room in data["rooms"] if eligible(room, query)
        ]
        matches = [code for score, code in sorted(scores, key=lambda pair: (-pair[0], pair[1]))
                   if score >= args.threshold][:30]
        samples.append((perf_counter() - start) * 1000)
        results.append(matches)
    args.output.write_text(json.dumps(results, ensure_ascii=False), encoding="utf-8")
    print(f"{ROOM_MODEL_VERSION}, queries={len(samples)}, score threshold={args.threshold}")
    print(f"Warm CPU embedding and local scoring P50={median(samples):.2f} ms, "
          f"P95={quantiles(samples, n=100, method='inclusive')[94]:.2f} ms")


if __name__ == "__main__":
    main()
