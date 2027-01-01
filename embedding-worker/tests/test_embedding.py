import math
import os

import pytest
from fastapi.testclient import TestClient

from app import create_app
from embedding import DIMENSION, MAX_TOKENS, ROOM_MODEL_VERSION, Embedder, EmbeddingInputError


@pytest.mark.parametrize("kind", ["query", "passage"])
def test_prefix_and_normalized_vector(fake_model, kind):
    vector = Embedder(fake_model).embed("  Gia hạn hợp đồng  ", kind)

    assert fake_model.calls == [f"{kind}: Gia hạn hợp đồng"]
    assert len(vector) == DIMENSION
    assert all(math.isfinite(value) for value in vector)
    assert math.hypot(*vector) == pytest.approx(1.0)


def test_counts_prefix_and_special_tokens_without_truncating(fake_model):
    embedder = Embedder(fake_model)
    embedder.embed("phòng " * 509, "query")
    with pytest.raises(EmbeddingInputError, match="512 tokens"):
        embedder.embed("phòng " * 510, "query")
    with pytest.raises(EmbeddingInputError, match="blank"):
        embedder.embed(" \n ", "passage")
    assert len(fake_model.calls) == 1


@pytest.mark.parametrize("vector", [[1.0], [math.inf] * DIMENSION, [math.nan] * DIMENSION, [0.0] * DIMENSION])
def test_rejects_invalid_model_output(fake_model, vector):
    fake_model.vector = vector
    with pytest.raises(RuntimeError):
        Embedder(fake_model).embed("xem phòng", "query")


@pytest.mark.parametrize("body", [
    {}, {"text": "\n ", "type": "query"}, {"text": "abc", "type": "document"},
    {"text": 12, "type": "query"}, {"text": "phòng " * 510, "type": "query"},
    {"text": "a" * 8193, "type": "query"},
])
def test_worker_rejects_invalid_requests(fake_model, body):
    with TestClient(create_app(lambda: Embedder(fake_model))) as client:
        assert client.post("/embed", json=body).status_code == 422
    assert fake_model.calls == []


def test_worker_loads_once_for_multiple_requests(fake_model):
    loads = []

    def load():
        loads.append(True)
        return Embedder(fake_model)

    with TestClient(create_app(load)) as client:
        assert client.get("/health").json() == {"status": "UP"}
        for kind in ("query", "passage"):
            response = client.post("/embed", json={"text": "Hợp đồng thuê", "type": kind})
            assert response.status_code == 200
            assert response.json() == {"dimension": 384, "embedding": fake_model.vector}

    assert loads == [True]
    assert fake_model.calls == ["query: Hợp đồng thuê", "passage: Hợp đồng thuê"]


def test_room_routes_share_the_existing_model_and_preserve_headings(fake_model):
    loads = []

    def load():
        loads.append(True)
        return Embedder(fake_model)

    with TestClient(create_app(load)) as client:
        assert client.post("/embed", json={"text": "Tài liệu", "type": "passage"}).status_code == 200
        passage = client.post("/embed-room", json={
            "type": "passage",
            "title": "Phòng " + "a " * 85,
            "propertyName": "Minh An",
            "address": "Quy Nhơn",
            "code": "M304",
            "description": "Có gác lửng. " + "phòng " * 660,
        })
        assert passage.status_code == 200
        assert passage.json()["modelVersion"] == ROOM_MODEL_VERSION
        query = client.post("/embed-room", json={"type": "query", "text": "Phòng có gác"})
        assert query.status_code == 200
        assert query.json()["modelVersion"] == ROOM_MODEL_VERSION
        assert client.post("/embed-room", json={"type": "query", "text": "x" * 201}).status_code == 422

    assert loads == [True]
    assert fake_model.calls[0] == "passage: Tài liệu"
    rendered = fake_model.calls[1]
    assert rendered.startswith("passage: Tên phòng:")
    assert all(field in rendered for field in ("Khu trọ: Minh An", "Vị trí: Quy Nhơn", "Mã phòng: M304", "Mô tả: Có gác"))
    assert len(rendered.split()) + 2 <= MAX_TOKENS
    assert fake_model.calls[2] == "query: Phòng có gác"


@pytest.mark.skipif(os.getenv("RAG_TEST_REAL_EMBEDDING") != "1", reason="real CPU model is opt-in")
def test_real_cpu_model():
    import torch

    from chunking import chunk_markdown

    embedder = Embedder.load()
    assert torch.version.cuda is None
    assert embedder.model.device.type == "cpu"
    text = "phòng " * 705
    assert [len(part.split()) for part in chunk_markdown(text, embedder.tokenizer)] == [384, 384, 65]

    with TestClient(create_app(lambda: embedder)) as client:
        for kind in ("query", "passage"):
            response = client.post("/embed", json={"text": "Tôi có thể gia hạn hợp đồng thuê không?", "type": kind})
            assert response.status_code == 200
            result = response.json()
            assert result["dimension"] == len(result["embedding"]) == DIMENSION
            assert math.hypot(*result["embedding"]) == pytest.approx(1.0, abs=1e-5)
        prefix_tokens = len(embedder.tokenizer("query:", add_special_tokens=True)["input_ids"])
        for total_tokens, expected_status in ((MAX_TOKENS, 200), (MAX_TOKENS + 1, 422)):
            boundary_text = " ".join(["phòng"] * (total_tokens - prefix_tokens))
            tokens = embedder.tokenizer(f"query: {boundary_text}", add_special_tokens=True)["input_ids"]
            assert len(tokens) == total_tokens
            response = client.post("/embed", json={"text": boundary_text, "type": "query"})
            assert response.status_code == expected_status
