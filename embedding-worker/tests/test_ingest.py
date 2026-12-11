import sys
from unittest.mock import Mock

import pytest

from embedding import Embedder
from ingest import main, prepare_document, replace_document


def test_prepare_uses_stable_ids_and_utf8(fake_model, tmp_path):
    path = tmp_path / "room-booking.md"
    path.write_text("# Tìm phòng\n\n" + "phòng " * 400, encoding="utf-8")
    document_id, title, source, chunks = prepare_document(path, Embedder(fake_model))

    assert (document_id, title, source) == ("rental-rag:room-booking", "Tìm phòng", "room-booking.md")
    assert [chunk["chunkIndex"] for chunk in chunks] == [1, 2]
    assert fake_model.calls == [f"passage: {chunk['content']}" for chunk in chunks]

    path.write_text("# Giữ phòng\nVăn bản mới", encoding="utf-8")
    new_id, new_title, _, updated_chunks = prepare_document(path, Embedder(fake_model))
    assert new_id == document_id
    assert new_title == "Giữ phòng"
    assert len(updated_chunks) == 1
    assert updated_chunks[0]["id"] == chunks[0]["id"]


@pytest.mark.parametrize("chunks", [[], [{"id": "rental-rag:room-booking:001"}]])
def test_replacement_scopes_cleanup_to_document(chunks):
    tx = Mock()
    replace_document(tx, "rental-rag:room-booking", "Tìm phòng", "room-booking.md", chunks)

    document, upsert, cleanup = tx.run.call_args_list
    assert "MERGE (d:Document" in document.args[0]
    assert "MERGE (d)-[:HAS_CHUNK]->(c)" in upsert.args[0]
    assert "(d:Document {id: $documentId})-[:HAS_CHUNK]->(c:Chunk)" in cleanup.args[0]
    assert cleanup.kwargs == {
        "documentId": "rental-rag:room-booking",
        "chunkPrefix": "rental-rag:room-booking:",
        "chunkIds": [chunk["id"] for chunk in chunks],
    }


@pytest.mark.parametrize("args", [[], ["--confirm-rentalrag"]])
def test_ingest_requires_confirmation_and_the_rental_uri(monkeypatch, capsys, args):
    monkeypatch.setattr(sys, "argv", ["ingest.py", *args])
    monkeypatch.setenv("NEO4J_URI", "bolt://127.0.0.1:7688")
    driver = Mock()
    monkeypatch.setattr("ingest.GraphDatabase.driver", driver)

    with pytest.raises(SystemExit) as failure:
        main()

    assert failure.value.code == 2
    assert "RentalRAG" in capsys.readouterr().err
    driver.assert_not_called()
