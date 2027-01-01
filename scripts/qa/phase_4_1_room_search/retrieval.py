"""Small offline mirror of Phase 3 Java ranking, checked against Java via parity."""
from collections import defaultdict
import math
import unicodedata

STOP_WORDS = frozenset("phong tro co toi can tim muon cho va voi o gan thue mot la khong".split())
WEIGHTS = (("code", 32, 8), ("title", 24, 6), ("property_name", 16, 4),
           ("address", 12, 3), ("description", 8, 2))
THRESHOLD, SEMANTIC_LIMIT, TOP_K = 0.905, 1000, 30
K, SEMANTIC_WEIGHT, KEYWORD_WEIGHT, CE_K = 60, 0.7, 0.3, 10


def normalize(value):
    if not value:
        return ""
    letters = []
    for char in unicodedata.normalize("NFKD", value.lower()):
        kind = unicodedata.category(char)[0]
        if kind == "M":
            continue
        letters.append("d" if char == "đ" else char if kind in "LN" else " ")
    return " ".join("".join(letters).split())


def keyword(query, rooms):
    phrase = normalize(query)
    terms = list(dict.fromkeys(phrase.split()))
    if not terms:
        return []
    tokens = [term for term in terms if term not in STOP_WORDS] or terms
    ranked = []
    for room in rooms:
        score = 0
        for field, phrase_weight, token_weight in WEIGHTS:
            field_value = normalize(room.get(field))
            if not field_value:
                continue
            bounded = f" {field_value} "
            score += phrase_weight if f" {phrase} " in bounded else 0
            score += token_weight * sum(f" {term} " in bounded for term in tokens)
        if score:
            ranked.append({"id": room["id"], "score": score, "exact": normalize(room["code"]) == phrase})
    return sorted(ranked, key=lambda r: (not r["exact"], -r["score"], r["id"]))


def semantic(query_vector, rooms, indexed):
    if not rooms or len(rooms) > SEMANTIC_LIMIT:
        return []
    ranked = []
    for room in rooms:
        room_id = room["id"]
        if room_id not in indexed:
            continue
        dot = 0.0
        for component, other in zip(query_vector, indexed[room_id], strict=True):
            dot += component * other
        score = (1 + max(-1, min(1, dot))) / 2
        if score >= THRESHOLD:
            ranked.append({"id": room_id, "score": score})
    return sorted(ranked, key=lambda row: (-row["score"], row["id"]))[:TOP_K]


def fuse(keywords, semantics):
    exact = {match["id"] for match in keywords if match["exact"]}
    scores = defaultdict(float)
    for rows, weight in ((keywords, KEYWORD_WEIGHT), (semantics, SEMANTIC_WEIGHT)):
        ids = dict.fromkeys(row["id"] for row in rows)
        for rank, room_id in enumerate(ids, 1):
            scores[room_id] += weight / (K + rank)
    return sorted(({"id": room_id, "score": score, "exact": room_id in exact}
                   for room_id, score in scores.items()),
                  key=lambda row: (not row["exact"], -row["score"], row["id"]))


def rerank(fused, logits):
    prefix = fused[:CE_K]
    if len(prefix) != len(logits) or not all(math.isfinite(float(score)) for score in logits):
        raise ValueError("Cross-Encoder must return one finite raw logit per candidate")
    # Python's stable sort preserves the RRF order for equal logits within each tier.
    scored = sorted((dict(row, logit=float(score)) for row, score in zip(prefix, logits, strict=True)),
                    key=lambda row: (not row["exact"], -row["logit"]))
    return scored + fused[CE_K:]


def filter_relevance(reranked, threshold):
    return [row for row in reranked[:CE_K] if row["exact"] or row["logit"] >= threshold]
