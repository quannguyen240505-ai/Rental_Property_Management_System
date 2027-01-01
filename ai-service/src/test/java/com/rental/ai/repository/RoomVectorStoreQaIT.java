package com.rental.ai.repository;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.rental.ai.exception.AiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;

import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "AI_ROOM_TEST_ISOLATED_NEO4J", matches = "1")
class RoomVectorStoreQaIT {
    // This IT never accepts a configurable or default demo server URL.
    private static final String URL = "bolt://127.0.0.1:17689";
    private static final String DB = "roomsearchqa";
    private static final String KEEP = "11111111-1111-4111-8111-111111111111";
    private static final String REMOVE = "22222222-2222-4222-8222-222222222222";

    @Test
    void createsSeparateSchemaAndPreservesKnowledgeGraphThroughFencedSyncAndPrune() {
        try (var driver = GraphDatabase.driver(URL, AuthTokens.none());
                var session = driver.session(SessionConfig.forDatabase(DB))) {
            assertThat(session.run("CALL db.info() YIELD name RETURN name").single().get("name").asString()).isEqualTo(DB);
            assertThat(session.run("MATCH (n) RETURN count(n) AS size").single().get("size").asLong())
                    .as("Dedicated QA database must start empty").isZero();

            var vector = new ArrayList<>(Collections.nCopies(384, 0.0));
            vector.set(0, 1.0);
            session.run("""
                    CREATE (:Document {id:'fixture-document'})-[:HAS_CHUNK]->
                           (:Chunk {id:'fixture-chunk', embedding:$embedding})
                    """, Map.of("embedding", vector)).consume();
            session.run("""
                    CREATE VECTOR INDEX rental_chunk_embedding IF NOT EXISTS FOR (c:Chunk) ON (c.embedding)
                    OPTIONS {indexConfig: {`vector.dimensions`: 384, `vector.similarity_function`: 'cosine'}}
                    """).consume();

            var store = new RoomVectorStore(driver, DB);
            String lease = store.acquireLease(Duration.ofMinutes(1));
            assertThat(lease).isNotBlank();
            assertThat(new RoomVectorStore(driver, DB).acquireLease(Duration.ofMinutes(1))).isNull();
            store.ensureSchema();
            new RoomVectorStore(driver, DB).ensureSchema();
            store.upsert(lease, List.of(new RoomVectorStore.Vector(KEEP, "first", "model", vector),
                    new RoomVectorStore.Vector(REMOVE, "old", "model", vector)));
            store.upsert(lease, List.of(new RoomVectorStore.Vector(KEEP, "updated", "model", vector)));
            assertThat(store.metadata(List.of(KEEP))).containsEntry(KEEP, new RoomVectorStore.Metadata("updated", "model"));
            assertThat(store.candidates(List.of(KEEP), "model")).extracting(RoomVectorStore.Candidate::id).containsExactly(KEEP);
            assertThat(store.candidates(List.of(KEEP), "another-model")).isEmpty();
            assertThatThrownBy(() -> store.prune(lease, List.of())).isInstanceOf(IllegalArgumentException.class);

            session.run("MATCH (s:RoomVectorSync) SET s.expiresAt = 0").consume();
            String freshLease = store.acquireLease(Duration.ofMinutes(1));
            assertThat(freshLease).isNotBlank().isNotEqualTo(lease);
            assertThatThrownBy(() -> store.prune(lease, List.of(KEEP))).isInstanceOf(AiException.class);
            assertThat(store.candidates(List.of(KEEP, REMOVE), "model")).hasSize(2);
            store.releaseLease(lease);
            store.prune(freshLease, List.of(KEEP));
            store.releaseLease(freshLease);

            assertThat(store.candidates(List.of(KEEP, REMOVE), "model")).extracting(RoomVectorStore.Candidate::id).containsExactly(KEEP);
            assertThat(session.run("""
                    MATCH (d:Document {id:'fixture-document'})-[:HAS_CHUNK]->(c:Chunk {id:'fixture-chunk'})
                    RETURN c.embedding AS embedding
                    """).single().get("embedding").asList(org.neo4j.driver.Value::asDouble)).isEqualTo(vector);
            assertThat(session.run("""
                    SHOW VECTOR INDEXES YIELD name WHERE name IN ['rental_chunk_embedding','rental_room_embedding'] RETURN name
                    """).list(row -> row.get("name").asString()))
                    .containsExactlyInAnyOrder("rental_chunk_embedding", "rental_room_embedding");
        }
    }
}
