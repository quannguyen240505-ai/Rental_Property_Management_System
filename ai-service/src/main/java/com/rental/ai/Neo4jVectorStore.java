package com.rental.ai;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.neo4j.driver.AccessMode;
import org.neo4j.driver.Driver;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.TransactionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
class Neo4jVectorStore {
    static final String INDEX_NAME = "rental_chunk_embedding";
    static final String INDEX_STATE_QUERY = """
            SHOW VECTOR INDEXES YIELD name, state WHERE name = $indexName RETURN state
            """;
    static final String NEAREST_QUERY = """
            CALL db.index.vector.queryNodes($indexName, $topK, $embedding)
            YIELD node, score
            MATCH (d:Document)-[:HAS_CHUNK]->(node)
            RETURN node.id AS chunkId, node.content AS content, node.chunkIndex AS chunkIndex,
                   d.title AS title, d.source AS source, score
            ORDER BY score DESC, chunkId ASC
            """;
    private static final TransactionConfig READ_TIMEOUT = TransactionConfig.builder()
            .withTimeout(Duration.ofSeconds(3)).build();

    private final Driver driver;
    private final SessionConfig sessionConfig;

    Neo4jVectorStore(Driver driver, @Value("${app.ai.neo4j.database}") String database) {
        this.driver = driver;
        sessionConfig = SessionConfig.builder().withDatabase(database).withDefaultAccessMode(AccessMode.READ).build();
    }

    List<Chunk> findNearest(List<Double> embedding, int topK) {
        try (var session = driver.session(sessionConfig); var tx = session.beginTransaction(READ_TIMEOUT)) {
            var index = tx.run(INDEX_STATE_QUERY, Map.of("indexName", INDEX_NAME));
            if (!index.hasNext() || !"ONLINE".equals(index.single().get("state").asString())) {
                throw new AiException(HttpStatus.SERVICE_UNAVAILABLE, "AI_VECTOR_INDEX_UNAVAILABLE",
                        "Chỉ mục tài liệu chưa sẵn sàng.");
            }
            var parameters = Map.of("indexName", INDEX_NAME, "topK", topK, "embedding", embedding);
            List<Chunk> chunks = tx.run(NEAREST_QUERY, parameters).list(row -> new Chunk(
                    row.get("chunkId").asString(), row.get("content").asString(), row.get("chunkIndex").asInt(),
                    row.get("title").asString(), row.get("source").asString(), row.get("score").asDouble()));
            tx.commit();
            return chunks;
        } catch (Neo4jException error) {
            throw new AiException(HttpStatus.SERVICE_UNAVAILABLE, "AI_NEO4J_UNAVAILABLE",
                    "Kho tài liệu Neo4j hiện không khả dụng.");
        }
    }

    record Chunk(String id, String content, int chunkIndex, String title, String source, double score) {}
}
