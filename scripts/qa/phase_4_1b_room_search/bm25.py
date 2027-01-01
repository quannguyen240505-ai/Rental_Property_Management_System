"""Offline BM25 and BM25F using independent NFC and accent-folded term statistics."""
from collections import Counter
from dataclasses import dataclass
import math
import re
import unicodedata

STOP = frozenset(("phong tro co toi can tim muon cho va voi o gan thue mot la khong minh vui long "
                  "gi nao giup xem nhung cac the thi nua duoc nhat khi hay cach lam canh tat ca "
                  "kem mot it tam chi do den toi da tro len xuong khoang tu gia trieu ngan "
                  "nghin dong vnd cu m2 m² tr").split())
ROOM_CONTEXT = frozenset(("phong tro thue studio homestay").split())
PLACE_CONTEXT = frozenset(("duong khu thanh pho quan phuong dia chi huyen tinh gan ben").split())
MEASURE = re.compile(r"\d+(?:tr|m[²2]|k|d|vnd|m)\d*", re.IGNORECASE)
STREAMS = ("nfc", "folded")
CONTENT = frozenset(("code", "title", "description"))


def fold(text):
    return "".join(c for c in unicodedata.normalize("NFD", text) if not unicodedata.category(c).startswith("M")).replace("đ", "d")


def tokens(text, stream):
    nfc = unicodedata.normalize("NFC", text.casefold())
    value = fold(nfc) if stream == "folded" else nfc
    # Keep combining marks belonging to a token in the NFC stream.
    return "".join(c if unicodedata.category(c)[0] in "LNM" else " " for c in value).split()


def terms(text, stream):
    return [word for word in tokens(text, stream)
            if fold(word) not in STOP and not word.isnumeric() and not MEASURE.fullmatch(fold(word))]


def exact_code(query, code):
    # Preserve the compatible Phase 3 exact-code tier, including accent/punctuation folding.
    from retrieval import normalize
    return bool(normalize(query)) and normalize(query) == normalize(code)


def bigrams(terms):
    return frozenset(zip(terms, terms[1:]))


@dataclass(frozen=True)
class Evidence:
    meaningful: int
    matched: int
    coverage: float
    nfc_matches: int
    content_matches: int
    place_only: bool
    location_request: bool
    accented_query: bool

    def passes(self, minimum):
        # One incidental token is insufficient even at 0.25. Explicit codes use a separate tier.
        return (self.matched >= 2 and self.coverage >= minimum
                and (self.content_matches > 0 or self.location_request and self.place_only)
                and (not self.accented_query or self.nfc_matches > 0))


class Corpus:
    def __init__(self, rooms, settings):
        self.settings = settings
        self.rooms = {r["id"]: r for r in rooms}
        self.fields = settings["fields"]
        self.tf, self.lengths, self.avg, self.df, self.phrases = {}, {}, {}, {}, {}
        for stream in STREAMS:
            self.build_stream(stream)

    def build_stream(self, stream):
        field_terms = {rid: {field: terms(room.get(field) or "", stream) for field in self.fields}
                       for rid, room in self.rooms.items()}
        self.tf[stream] = {rid: {f: Counter(words) for f, words in fields.items()}
                           for rid, fields in field_terms.items()}
        self.lengths[stream] = {rid: {f: len(words) for f, words in fields.items()}
                                for rid, fields in field_terms.items()}
        self.avg[stream] = {f: sum(lengths[f] for lengths in self.lengths[stream].values()) / max(1, len(self.rooms))
                            for f in self.fields}
        self.df[stream] = Counter()
        self.phrases[stream] = {rid: {f: bigrams(words) for f, words in fields.items()}
                                for rid, fields in field_terms.items()}
        for fields in self.tf[stream].values():
            self.df[stream].update(set().union(*(set(counts) for counts in fields.values())))

    def query(self, text):
        query_terms = {stream: terms(text, stream) for stream in STREAMS}
        raw_fold = set(tokens(text, "folded"))
        return (query_terms, {stream: bigrams(words) for stream, words in query_terms.items()},
                bool(raw_fold & ROOM_CONTEXT) and bool(raw_fold & PLACE_CONTEXT),
                any(fold(word) != word for word in query_terms["nfc"]))

    def evidence(self, query_parts, room_id):
        query_terms, _, location, accented = query_parts
        folded = set(query_terms["folded"])
        fields = self.tf["folded"][room_id]
        present = set().union(*(set(f) for f in fields.values()))
        matches = folded & present
        content = matches.intersection(set().union(*(set(fields[k]) for k in CONTENT)))
        nfc_fields = self.tf["nfc"][room_id]
        nfc_present = set().union(*(set(f) for f in nfc_fields.values()))
        return Evidence(len(folded), len(matches), len(matches) / len(folded) if folded else 0.0,
                        len(set(query_terms["nfc"]) & nfc_present), len(content),
                        bool(matches) and not content, location, accented)

    def term_score(self, stream, rid, term, field_aware):
        settings = self.settings
        k1, b = settings["k1"], settings["b"]
        freqs = self.tf[stream][rid]
        lengths = self.lengths[stream][rid]
        average = self.avg[stream]
        if field_aware:
            tf = sum(weight * freqs[field][term] / (1 - b + b * lengths[field] / (average[field] or 1.0))
                     for field, weight in self.fields.items())
            divisor = tf + k1
        else:
            tf = sum(count[term] for count in freqs.values())
            divisor = tf + k1 * (1 - b + b * sum(lengths.values()) / (sum(average.values()) or 1.0))
        df = self.df[stream][term]
        idf = math.log1p((len(self.rooms) - df + 0.5) / (df + 0.5))
        return idf * (k1 + 1) * tf / divisor if tf else 0.0

    def stream_score(self, room_id, stream, query_parts, field_aware):
        query_terms, phrases, _, _ = query_parts
        score = sum(self.term_score(stream, room_id, word, field_aware)
                    for word in dict.fromkeys(query_terms[stream]))
        # Capped bonus for at least one consecutive meaningful bigram in a single field.
        if phrases[stream]:
            boost = max((weight / max(self.fields.values()) for field, weight in self.fields.items()
                         if phrases[stream] & self.phrases[stream][room_id][field]), default=0.0)
            score += boost * self.settings[f"{stream}_phrase_bonus"]
        return score

    def rank(self, text, ids, *, field_aware=False, stream="blend", query_parts=None):
        query = self.query(text) if query_parts is None else query_parts
        rows = []
        styles = {"nfc": self.settings["nfc_weight"], "folded": self.settings["folded_weight"]} if stream == "blend" else {stream: 1.0}
        for rid in ids:
            score = sum(weight * self.stream_score(rid, form, query, field_aware) for form, weight in styles.items())
            exact = exact_code(text, self.rooms[rid]["code"])
            if score > 0 or exact:
                rows.append({"id": rid, "score": score, "exact": exact})
        return sorted(rows, key=lambda row: (not row["exact"], -row["score"], row["id"]))
