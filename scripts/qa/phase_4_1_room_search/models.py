"""Load the two pinned models offline and reuse the production E5 Embedder."""
from importlib import metadata
import os
from pathlib import Path
import platform
import random
import subprocess
import sys
from time import perf_counter_ns

from dataset import SEED

ROOT = Path(__file__).resolve().parents[3]
E5_MODEL = "intfloat/multilingual-e5-small"
E5_REV = "614241f622f53c4eeff9890bdc4f31cfecc418b3"
CE_MODEL = "cross-encoder/mmarco-mMiniLMv2-L12-H384-v1"
CE_REV = "1427fd652930e4ba29e8149678df786c240d8825"
CE_MAX_LENGTH = 512


def elapsed_ms(start):
    return (perf_counter_ns() - start) / 1e6


def configure(threads):
    os.environ.setdefault("HF_HOME", r"D:\AI\Models")
    os.environ.setdefault("HF_HUB_CACHE", str(Path(os.environ["HF_HOME"]) / "hub"))
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["TRANSFORMERS_OFFLINE"] = "1"
    os.environ["TOKENIZERS_PARALLELISM"] = "false"
    # Pin intra-op threads before inference, and report inter-op separately.
    import numpy as np
    import torch

    torch.set_num_threads(threads)
    torch.set_num_interop_threads(1)
    random.seed(SEED)
    np.random.seed(SEED)
    torch.manual_seed(SEED)


def cache_snapshot(model, revision):
    cache = Path(os.environ["HF_HUB_CACHE"])
    folder = cache / ("models--" + model.replace("/", "--")) / "snapshots" / revision
    for name in ("config.json", "model.safetensors", "tokenizer.json"):
        if not (folder / name).is_file():
            raise FileNotFoundError(f"Missing cached {model}@{revision}/{name}")
    return folder


def environment(threads):
    def packages(name):
        try:
            return metadata.version(name)
        except metadata.PackageNotFoundError:
            return None
    return {"python": platform.python_version(), "python_implementation": platform.python_implementation(),
            "platform": platform.platform(), "processor": platform.processor(), "logical_cpus": os.cpu_count(),
            "packages": {name: packages(name) for name in (
                "torch", "sentence-transformers", "transformers", "tokenizers", "huggingface-hub", "numpy", "safetensors", "psutil")},
            "threads": threads, "interop_threads": 1, "seed": SEED,
            "repo_head": subprocess.check_output(["git", "-C", str(ROOT), "rev-parse", "HEAD"], text=True).strip(),
            "offline": {"HF_HOME": os.environ["HF_HOME"], "HF_HUB_CACHE": os.environ["HF_HUB_CACHE"],
                        "HF_HUB_OFFLINE": "1", "TRANSFORMERS_OFFLINE": "1",
                        "local_files_only": True, "trust_remote_code": False},
            "models": {"e5": {"id": E5_MODEL, "revision": E5_REV, "dimension": 384, "version_suffix": "room-v1"},
                       "ce": {"id": CE_MODEL, "revision": CE_REV, "activation": "Identity", "max_length": CE_MAX_LENGTH}}}


def load_models(threads):
    configure(threads)
    e5_path = cache_snapshot(E5_MODEL, E5_REV)
    ce_path = cache_snapshot(CE_MODEL, CE_REV)
    import torch
    from sentence_transformers import CrossEncoder, SentenceTransformer

    sys.path.insert(0, str(ROOT / "embedding-worker"))
    from embedding import Embedder, MODEL_REVISION, MAX_TOKENS

    if MODEL_REVISION != E5_REV:
        raise ValueError("Pinned E5 differs from the production worker")
    start = perf_counter_ns()
    e5 = SentenceTransformer(str(e5_path), device="cpu", local_files_only=True,
                             trust_remote_code=False, model_kwargs={"use_safetensors": True})
    e5.max_seq_length = MAX_TOKENS
    embedder = Embedder(e5)
    e5_ms = elapsed_ms(start)
    start = perf_counter_ns()
    ce = CrossEncoder(str(ce_path), device="cpu", local_files_only=True, trust_remote_code=False,
                      activation_fn=torch.nn.Identity(), max_length=CE_MAX_LENGTH,
                      model_kwargs={"use_safetensors": True})
    return embedder, ce, {"e5_ms": e5_ms, "cross_encoder_ms": elapsed_ms(start)}


def index_rooms(embedder, rooms):
    return {room["id"]: embedder.embed_room_passage(room["title"], room["property_name"], room["address"],
                                                   room["code"], room["description"])
            for room in rooms}


def cross_documents(rooms):
    # Only public fields. Explicit amenity annotations and labels stay out of inference.
    return {r["id"]: f"Tên phòng: {r['title']}\nMã phòng: {r['code']}\nKhu trọ: {r['property_name']}\n"
                    f"Địa chỉ: {r['address']}\nGiá thuê: {r['monthly_rent']} VND/tháng\n"
                    f"Diện tích: {r['area']} m²\nMô tả: {r['description']}" for r in rooms}


def predict(ce, pairs, batch_size):
    if not pairs:
        return []
    return [float(logit) for logit in ce.predict(pairs, batch_size=batch_size, show_progress_bar=False)]
