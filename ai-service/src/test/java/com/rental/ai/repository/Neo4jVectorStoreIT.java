package com.rental.ai.repository;

import java.util.Comparator;
import java.util.Map;

import com.rental.ai.dto.Chunk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.neo4j.driver.AccessMode;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.Value;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "RAG_TEST_RENTALRAG", matches = "1")
class Neo4jVectorStoreIT {
    @Test
    void retrievesIngestedRentalChunksInSimilarityOrder() {
        String password = System.getenv("NEO4J_PASSWORD");
        assertThat(password).as("NEO4J_PASSWORD").isNotBlank();
        String username = System.getenv().getOrDefault("NEO4J_USERNAME", "neo4j");
        try (var driver = GraphDatabase.driver("bolt://127.0.0.1:7687", AuthTokens.basic(username, password));
                var session = driver.session(SessionConfig.builder().withDatabase("neo4j")
                        .withDefaultAccessMode(AccessMode.READ).build())) {
            var row = session.run("""
                    MATCH (d:Document {id: $documentId})-[:HAS_CHUNK]->(c:Chunk {chunkIndex: 1})
                    RETURN c.id AS chunkId, c.embedding AS embedding
                    """, Map.of("documentId", "rental-rag:rental-contract")).single();
            var embedding = row.get("embedding").asList(Value::asDouble);
            assertThat(embedding).hasSize(384);
            var chunks = new Neo4jVectorStore(driver, "neo4j").findNearest(embedding, 5);
            assertThat(chunks).extracting(Chunk::id).contains(row.get("chunkId").asString());
            assertThat(chunks).extracting(Chunk::score).isSortedAccordingTo(Comparator.reverseOrder());
        }
    }
}
