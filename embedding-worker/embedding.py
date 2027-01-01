import math
from threading import Lock
from typing import Literal

MODEL_NAME = "intfloat/multilingual-e5-small"
MODEL_REVISION = "614241f622f53c4eeff9890bdc4f31cfecc418b3"
MAX_TOKENS = 512
DIMENSION = 384
ROOM_MODEL_VERSION = f"{MODEL_NAME}@{MODEL_REVISION}:room-v1"
EmbeddingType = Literal["query", "passage"]


class EmbeddingInputError(ValueError):
    pass


class Embedder:
    def __init__(self, model):
        self.model = model
        self.tokenizer = model.tokenizer
        self.lock = Lock()

    @classmethod
    def load(cls):
        from sentence_transformers import SentenceTransformer

        model = SentenceTransformer(
            MODEL_NAME, revision=MODEL_REVISION, device="cpu", trust_remote_code=False,
            model_kwargs={"use_safetensors": True},
        )
        model.max_seq_length = MAX_TOKENS
        return cls(model)

    def embed(self, text: str, kind: EmbeddingType) -> list[float]:
        text = text.strip()
        if not text:
            raise EmbeddingInputError("Text must not be blank")

        prefixed = f"{kind}: {text}"
        # Tokenization and inference share a tokenizer in the loaded model.
        with self.lock:
            if self._count(prefixed) > MAX_TOKENS:
                raise EmbeddingInputError(f"Input exceeds {MAX_TOKENS} tokens including prefix and special tokens")
            return self._encode(prefixed)

    def embed_room_passage(
        self, title: str, property_name: str, address: str, code: str, description: str
    ) -> list[float]:
        with self.lock:
            # Give every heading its own budget so an oversized value cannot remove the other fields.
            fields = (
                ("Tên phòng: ", title, 84),
                ("Khu trọ: ", property_name, 72),
                ("Vị trí: ", address, 92),
                ("Mã phòng: ", code, 48),
            )
            lines = [self._fit_prefix(label, value, limit) for label, value, limit in fields if value]
            heading = "passage: " + "\n".join(lines)
            passage = self._fit_prefix(heading + "\nMô tả: ", description, MAX_TOKENS) if description else heading
            if self._count(passage) > MAX_TOKENS:
                raise EmbeddingInputError("Room headings exceed the token budget")
            return self._encode(passage)

    def _count(self, text: str) -> int:
        return len(self.tokenizer(text, add_special_tokens=True, truncation=False, verbose=False)["input_ids"])

    def _fit_prefix(self, prefix: str, text: str, limit: int) -> str:
        if self._count(prefix + text) <= limit:
            return prefix + text
        left, right = 0, len(text)
        # Keep the largest fitting prefix found. Every candidate is checked with the actual tokenizer.
        while right - left > 1:
            middle = (left + right) // 2
            if self._count(prefix + text[:middle]) <= limit:
                left = middle
            else:
                right = middle
        return prefix + text[:left].rstrip()

    def _encode(self, prefixed: str) -> list[float]:
        encoded = self.model.encode(prefixed, normalize_embeddings=True, show_progress_bar=False)
        vector = [float(value) for value in encoded]
        if len(vector) != DIMENSION or not all(math.isfinite(value) for value in vector):
            raise RuntimeError(f"Expected {DIMENSION} finite embedding components")
        if not math.isclose(math.hypot(*vector), 1.0, abs_tol=1e-5):
            raise RuntimeError("Expected an L2-normalized embedding")
        return vector
