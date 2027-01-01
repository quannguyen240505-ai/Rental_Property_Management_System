"""Select 4.1B configurations from the original RAW calibration set only."""
import argparse

from bm25 import Corpus
from collect_dense import validate_cache
from common import check_lock, cohorts, file_sha, object_sha, out_path, read, write_json
from dataset import hard_eligible
from experiment import choose, prepare


def run(path):
    output = out_path(path)
    lock = check_lock(output)
    protocol = lock["protocol"]
    catalog = cohorts()
    dense_path = output / "dense_main.json"
    cached = read(dense_path)
    validate_cache(cached, lock, {"main": catalog["main"]})
    rooms, queries = catalog["main"]
    room_index = {r["id"]: r for r in rooms}
    corpus = Corpus([r for r in rooms if hard_eligible(r, {})], protocol["bm25"])
    cases = [prepare(corpus, room_index, q, cached["cohorts"]["main"]["queries"][q["id"]], "raw")
             for q in queries if q["split"] == "calibration"]
    if len(cases) != 60:
        raise ValueError("Only the original 60 calibration queries can select configurations")
    gates, sweep, bm25, gate = choose(cases, protocol, room_index)
    configuration = {"fixture_sha256": lock["fixture_sha256"], "protocol_sha256": object_sha(protocol),
                     "dense_main_sha256": file_sha(dense_path), "selector": "calibration/raw_only",
                     "query_ids": [case.query["id"] for case in cases],
                     "family_selection": gates, "primary_bm25": bm25, "primary_gate": gate,
                     "primary_gate_qualified_on_calibration": gates[gate]["qualified"]}
    write_json(output / "configuration_lock.json", configuration, once=True)
    write_json(output / "gate_calibration_sweep.json", sweep)
    print(f"Frozen before confirmation: BM25={bm25}; Gate={gate}; "
          f"calibration qualification={gates[gate]['qualified']}; {sum(map(len,sweep.values()))} gate trials")
    for method, row in gates.items():
        print(method, row["qualified"], row["spec"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True)
    run(parser.parse_args().output)
