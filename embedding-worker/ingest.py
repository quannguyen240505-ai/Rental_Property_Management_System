import argparse
import os
from pathlib import Path

from neo4j import GraphDatabase

from chunking import chunk_markdown
from embedding import Embedder

RENTAL_URI = "bolt://127.0.0.1:7687"
RENTAL_DATABASE = "neo4j"
INDEX_NAME = "rental_chunk_embedding"
KNOWLEDGE_BASE = Path(__file__).resolve().parents[1] / "knowledge-base"

SCHEMA = (
    "CREATE CONSTRAINT rental_document_id IF NOT EXISTS FOR (d:Document) REQUIRE d.id IS UNIQUE",
    "CREATE CONSTRAINT rental_chunk_id IF NOT EXISTS FOR (c:Chunk) REQUIRE c.id IS UNIQUE",
    """
    CREATE VECTOR INDEX rental_chunk_embedding IF NOT EXISTS
    FOR (c:Chunk) ON (c.embedding)
    OPTIONS {indexConfig: {`vector.dimensions`: 384, `vector.similarity_function`: 'cosine'}}
    """,
)


def replace_document(tx, document_id: str, title: str, source: str, chunks: list[dict]):
    # Updating the document first serializes concurrent replacements of the same document.
    tx.run(
        "MERGE (d:Document {id: $documentId}) SET d.title = $title, d.source = $source",
        documentId=document_id, title=title, source=source,
    ).consume()
    tx.run(
        """
        MATCH (d:Document {id: $documentId})
        UNWIND $chunks AS chunk
        MERGE (c:Chunk {id: chunk.id})
        SET c.content = chunk.content, c.chunkIndex = chunk.chunkIndex, c.embedding = chunk.embedding
        MERGE (d)-[:HAS_CHUNK]->(c)
        """,
        documentId=document_id, chunks=chunks,
    ).consume()
    tx.run(
        """
        MATCH (d:Document {id: $documentId})-[:HAS_CHUNK]->(c:Chunk)
        WHERE c.id STARTS WITH $chunkPrefix AND NOT (c.id IN $chunkIds)
        DETACH DELETE c
        """,
        documentId=document_id, chunkPrefix=f"{document_id}:", chunkIds=[chunk["id"] for chunk in chunks],
    ).consume()


def prepare_document(path: Path, embedder: Embedder) -> tuple[str, str, str, list[dict]]:
    text = path.read_text(encoding="utf-8-sig")
    title = next((line[2:].strip() for line in text.splitlines() if line.startswith("# ")), "") or path.stem
    document_id = f"rental-rag:{path.stem}"
    content = chunk_markdown(text, embedder.tokenizer)
    chunks = [
        {
            "id": f"{document_id}:{index:03d}",
            "content": passage,
            "chunkIndex": index,
            "embedding": embedder.embed(passage, "passage"),
        }
        for index, passage in enumerate(content, start=1)
    ]
    return document_id, title, path.name, chunks


def main():
    parser = argparse.ArgumentParser(description="Ingest the UTF-8 Rental RAG knowledge base")
    parser.add_argument("--confirm-rentalrag", action="store_true",
                        help="Confirm RentalRAG owns the local Bolt port before allowing writes")
    args = parser.parse_args()
    if not args.confirm_rentalrag:
        parser.error("Verify that the running Neo4j Desktop instance is RentalRAG before using --confirm-rentalrag")

    uri = os.getenv("NEO4J_URI", RENTAL_URI)
    database = os.getenv("NEO4J_DATABASE", RENTAL_DATABASE)
    if uri != RENTAL_URI or database != RENTAL_DATABASE:
        parser.error(f"RentalRAG must be at {RENTAL_URI}, database {RENTAL_DATABASE}")

    password = os.getenv("NEO4J_PASSWORD")
    if not password:
        parser.error("Set NEO4J_PASSWORD in the local process environment")

    documents = sorted(KNOWLEDGE_BASE.glob("*.md"))
    if not documents:
        parser.error("No Markdown documents found in knowledge-base")

    embedder = Embedder.load()
    auth = (os.getenv("NEO4J_USERNAME", "neo4j"), password)
    with GraphDatabase.driver(uri, auth=auth, connection_timeout=3) as driver, driver.session(database=database) as session:
        for statement in SCHEMA:
            session.run(statement).consume()
        for path in documents:
            document = prepare_document(path, embedder)
            session.execute_write(replace_document, *document)
            print(f"{path.name}: {len(document[3])} chunks")
        session.run("CALL db.awaitIndex($name, $seconds)", name=INDEX_NAME, seconds=30).consume()
    print(f"Vector index {INDEX_NAME} is ONLINE")


if __name__ == "__main__":
    main()
