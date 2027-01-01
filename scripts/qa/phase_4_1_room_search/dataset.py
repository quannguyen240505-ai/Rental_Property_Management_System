"""Frozen synthetic room fixtures and label validation. No model is used here."""
from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path
from uuid import UUID

FIXTURES = Path(__file__).resolve().parent / "fixtures"
COUNTS = dict(exact_keyword=10, semantic_synonym=15, long_multi_constraint=20,
              numeric_constraint=15, location=10, negation=10, no_matching=10,
              out_of_domain=10)
SEED = 41041


def matches(room, constraint):
    kind, value = constraint["type"], constraint["value"]
    if kind in {"present", "absent"}:
        return value in room[kind]
    if kind == "property":
        return room["property_key"] == value
    if kind == "code":
        return room["code"] == value
    if kind == "max_rent":
        return room["monthly_rent"] <= value
    if kind == "min_area":
        return room["area"] >= value
    raise ValueError(f"Unknown constraint {kind}")


def hard_eligible(room, filters):
    return (room["published"] and room["status"] == "AVAILABLE"
            and room["property_key"] == filters.get("property", room["property_key"])
            and room["monthly_rent"] <= filters.get("max_rent", room["monthly_rent"])
            and room["area"] >= filters.get("min_area", room["area"]))


def structured_filters(query, view):
    if view == "raw":
        return {}
    if view != "oracle":
        raise ValueError(f"Unknown view {view}")
    return {c["type"]: c["value"] for c in query["mandatory"]
            if c["type"] in {"property", "max_rent", "min_area"}}


def label(room, query):
    if not query["in_domain"] or not hard_eligible(room, {}) or not all(
            matches(room, c) for c in query["mandatory"]):
        return 0
    preferences = query["preferences"]
    met = sum(matches(room, c) for c in preferences)
    return 3 if met == len(preferences) else 2 if met else 1


def load():
    data = {name: json.loads((FIXTURES / f"{name}.json").read_text(encoding="utf-8"))
            for name in ("rooms", "queries", "split")}
    validate(data["rooms"], data["queries"], data["split"])
    return data["rooms"]["rooms"], data["queries"], data["split"]


def fingerprint():
    return {path.name: hashlib.sha256(path.read_bytes().replace(b"\r\n", b"\n")).hexdigest()
            for path in sorted(FIXTURES.glob("*.json"))}


def require(test, detail):
    if not test:
        raise ValueError(detail)


def validate(catalog, queries, split):
    rooms, vocabulary = catalog["rooms"], set(catalog["amenity_vocabulary"])
    by_id = {room["id"]: room for room in rooms}
    codes = {room["code"] for room in rooms}
    properties = {}
    require(len(rooms) >= 30 and len(by_id) == len(codes) == len(rooms), "Room IDs and codes must be unique")
    for room in rooms:
        require(str(UUID(room["id"])) == room["id"] and str(UUID(room["property_id"])) == room["property_id"],
                f"Invalid UUID for {room['code']}")
        require(all(isinstance(room[f], str) and room[f].strip()
                    for f in ("code", "title", "description", "property_name", "address")), f"Missing text for {room['code']}")
        states = [set(room[state]) for state in ("present", "absent", "unknown")]
        require(set.union(*states) == vocabulary and sum(map(len, states)) == len(vocabulary)
                and all(len(room[key]) == len(values) for key, values in zip(("present", "absent", "unknown"), states)),
                f"Amenity state must be explicit and disjoint for {room['code']}")
        key = room["property_key"]
        identity = room["property_id"], room["property_name"], room["address"]
        require(properties.setdefault(key, identity) == identity, f"Property metadata mismatch for {key}")
        require(type(room["published"]) is bool and room["status"] in {"AVAILABLE", "RESERVED", "OCCUPIED", "MAINTENANCE"}
                and all(type(room[x]) is int and room[x] > 0 for x in ("monthly_rent", "area")), f"Bad fields for {room['code']}")

    require(len(queries) == 100 and Counter(q["category"] for q in queries) == COUNTS, "Incorrect category totals")
    require(split["seed"] == SEED, "Unexpected split seed")
    groups = defaultdict(set)
    signatures = {}
    for q in queries:
        require(q["text"] == q["text"].strip() and 1 <= len(q["text"]) <= 200 and q["explanation"].strip(), q["id"])
        require(q["in_domain"] == (q["category"] != "out_of_domain"), f"Invalid domain for {q['id']}")
        for key in ("mandatory", "preferences"):
            conditions = q[key]
            require(len({(c["type"], c["value"]) for c in conditions}) == len(conditions), f"Duplicate condition for {q['id']}")
            for c in conditions:
                kind, value = c["type"], c["value"]
                require((kind in {"present", "absent"} and value in vocabulary)
                        or (kind == "property" and value in properties)
                        or (kind == "code" and value in codes)
                        or (kind in {"max_rent", "min_area"} and type(value) is int and value >= 0), f"Invalid constraint for {q['id']}")
        groups[q["intent_group"]].add(q["split"])
        if q["mandatory"]:
            signature = tuple(tuple(sorted((c["type"], c["value"]) for c in q[key]))
                              for key in ("mandatory", "preferences"))
            require(signatures.setdefault(signature, q["intent_group"]) == q["intent_group"],
                    f"Repeated structured intent outside its group for {q['id']}")
        expected = {rid: grade for rid, room in by_id.items() if (grade := label(room, q))}
        require(q["grades"] == expected and sorted(q["relevant_room_ids"]) == sorted(expected)
                and q["expected_empty"] == (not expected), f"Ground Truth mismatch for {q['id']}")
        require(q["category"] not in {"out_of_domain", "no_matching"} or not expected, f"Unexpected positive for {q['id']}")
        require(all(hard_eligible(by_id[rid], structured_filters(q, "oracle")) for rid in expected), f"Oracle removes a label for {q['id']}")

    require(all(len(parts) == 1 for parts in groups.values()), "Intent group crosses split")
    all_ids = []
    for name, numerator in (("calibration", 3), ("held_out", 2)):
        selected = [q for q in queries if q["split"] == name]
        require(split[name] == [q["id"] for q in selected], f"Split manifest differs for {name}")
        require(Counter(q["category"] for q in selected) == {k: v * numerator // 5 for k, v in COUNTS.items()},
                f"Split is not stratified for {name}")
        all_ids.extend(split[name])
    require(len(all_ids) == len(set(all_ids)) == 100, "Query IDs or split invalid")
