import math
from threading import Lock
from typing import Literal

MODEL_NAME = "intfloat/multilingual-e5-small"
MODEL_REVISION = "614241f622f53c4eeff9890bdc4f31cfecc418b3"
MAX_TOKENS = 512
DIMENSION = 384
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
            token_ids = self.tokenizer(
                prefixed, add_special_tokens=True, truncation=False, verbose=False
            )["input_ids"]
            if len(token_ids) > MAX_TOKENS:
                raise EmbeddingInputError(f"Input exceeds {MAX_TOKENS} tokens including prefix and special tokens")
            encoded = self.model.encode(prefixed, normalize_embeddings=True, show_progress_bar=False)

        vector = [float(value) for value in encoded]
        if len(vector) != DIMENSION or not all(math.isfinite(value) for value in vector):
            raise RuntimeError(f"Expected {DIMENSION} finite embedding components")
        if not math.isclose(math.hypot(*vector), 1.0, abs_tol=1e-5):
            raise RuntimeError("Expected an L2-normalized embedding")
        return vector
