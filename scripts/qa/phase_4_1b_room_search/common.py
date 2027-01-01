"""Load the frozen fixtures and lock the 4.1B protocol without touching 4.1A files."""
import hashlib
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
PRIOR_CODE = HERE.parent / "phase_4_1_room_search"
# Reuse the original label, eligibility, Phase 3 rank and metrics implementations.
sys.path.insert(0, str(PRIOR_CODE))
from dataset import fingerprint, label, load, structured_filters

E5_ID = "intfloat/multilingual-e5-small"
E5_REVISION = "614241f622f53c4eeff9890bdc4f31cfecc418b3"
VIEWS = ("raw", "oracle")


def read(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def sha_bytes(data):
    return hashlib.sha256(data).hexdigest()


def file_sha(path):
    return sha_bytes(Path(path).read_bytes())


def object_sha(data):
    return sha_bytes(json.dumps(data, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8"))


def fixture_hashes():
    return {"phase_4_1a": fingerprint(), "phase_4_1b": {
        p.name: sha_bytes(p.read_bytes().replace(b"\r\n", b"\n")) for p in sorted((HERE / "fixtures").glob("*.json"))
    }}


def out_path(path):
    result = Path(path).resolve()
    if result == ROOT or ROOT in result.parents or any(p.name.casefold() == "phase_4_1_benchmark" for p in (result, *result.parents)):
        raise ValueError("Use a separate output directory outside Git and Phase 4.1A")
    result.mkdir(parents=True, exist_ok=True)
    return result


def write_json(path, data, *, once=False):
    if once and path.exists():
        if read(path) != data:
            raise ValueError(f"Different lock already exists: {path.name}")
        return
    with path.open("x" if once else "w", encoding="utf-8", newline="\n") as output:
        json.dump(data, output, ensure_ascii=False, allow_nan=False, indent=2)
        output.write("\n")


def protocol():
    return read(HERE / "fixtures/protocol.json")


def cohorts():
    rooms, queries, _ = load()
    new = read(HERE / "fixtures/confirmation_queries.json")
    stress = read(HERE / "fixtures/passport_collision.json")
    if not ({q["text"] for q in queries}.isdisjoint({q["text"] for q in new})
            and {q["intent_group"] for q in queries}.isdisjoint({q["intent_group"] for q in new})):
        raise ValueError("Confirmation queries overlap the original dataset")
    for qset, catalog in ((new, rooms), (stress["queries"], stress["rooms"])):
        if len({q["id"] for q in qset}) != len(qset):
            raise ValueError("Duplicated confirmation ID")
        for q in qset:
            expected = {r["id"]: grade for r in catalog if (grade := label(r, q))}
            if (q["grades"] != expected or set(q["relevant_room_ids"]) != set(expected)
                    or q["expected_empty"] != (not expected) or not q["explanation"]
                    or not (1 <= len(q["text"]) <= 200)):
                raise ValueError(f"Invalid frozen label: {q['id']}")
    return {"main": (rooms, queries), "confirmation": (rooms, new), "collision": (stress["rooms"], stress["queries"])}


def freeze(out, prior):
    old = read(prior)
    model = old["started_configuration"]["models"]["e5"]
    hashes = fixture_hashes()
    if (old["fixture_sha256"] != hashes["phase_4_1a"]
            or (model["id"], model["revision"], model["dimension"], model["version_suffix"]) !=
                (E5_ID, E5_REVISION, 384, "room-v1")):
        raise ValueError("Phase 4.1A fixture or E5 does not match")
    lock = {"fixture_sha256": hashes, "prior_raw_sha256": file_sha(prior), "protocol": protocol()}
    write_json(out / "protocol_lock.json", lock, once=True)
    return lock


def check_lock(out):
    lock = read(out / "protocol_lock.json")
    if lock["fixture_sha256"] != fixture_hashes() or lock["protocol"] != protocol():
        raise ValueError("Protocol or fixture changed after lock")
    return lock


def eligibility_filters(query, view):
    return structured_filters(query, view)
