package com.rental.ai.repository;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.rental.ai.exception.AiException;
import com.rental.ai.integration.RoomEmbeddingClient;
import org.neo4j.driver.AccessMode;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Record;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.Transaction;
import org.neo4j.driver.TransactionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class RoomVectorStore {
    static final String ROOM_CONSTRAINT = """
            CREATE CONSTRAINT rental_room_id IF NOT EXISTS FOR (r:RoomVector) REQUIRE r.roomId IS UNIQUE
            """;
    static final String ROOM_INDEX = """
            CREATE VECTOR INDEX rental_room_embedding IF NOT EXISTS FOR (r:RoomVector) ON (r.embedding)
            OPTIONS {indexConfig: {`vector.dimensions`: 384, `vector.similarity_function`: 'cosine'}}
            """;
    static final String LEASE_CONSTRAINT = """
            CREATE CONSTRAINT rental_room_sync_name IF NOT EXISTS FOR (s:RoomVectorSync) REQUIRE s.name IS UNIQUE
            """;
    // Take an exclusive lock before reading the lease, including on already-existing rows.
    static final String ACQUIRE_LEASE = """
            MERGE (s:RoomVectorSync {name: 'property-snapshot'})
            SET s.revision = coalesce(s.revision, 0) + 1
            WITH s, timestamp() AS now
            WHERE s.token IS NULL OR s.expiresAt <= now
            SET s.token = $token, s.expiresAt = now + $ttl
            RETURN count(s) AS matched
            """;
    static final String CHECK_LEASE = """
            MATCH (s:RoomVectorSync {name: 'property-snapshot'})
            SET s.revision = coalesce(s.revision, 0) + 1
            WITH s WHERE s.token = $token AND s.expiresAt > timestamp()
            RETURN count(s) AS matched
            """;
    static final String RELEASE_LEASE = """
            MATCH (s:RoomVectorSync {name: 'property-snapshot'})
            SET s.revision = coalesce(s.revision, 0) + 1
            WITH s WHERE s.token = $token
            REMOVE s.token, s.expiresAt
            """;
    static final String UNIQUE_SCHEMA = """
            SHOW CONSTRAINTS YIELD type, labelsOrTypes, properties
            WHERE type IN ['UNIQUENESS', 'NODE_PROPERTY_UNIQUENESS']
                AND labelsOrTypes = [$label] AND properties = [$property]
            RETURN count(*) AS matched
            """;
    static final String VECTOR_SCHEMA = """
            SHOW VECTOR INDEXES YIELD name, labelsOrTypes, properties, options, state
            WHERE name = 'rental_room_embedding'
            RETURN labelsOrTypes AS labels, properties, options.indexConfig AS config, state
            """;
    static final String METADATA = """
            MATCH (r:RoomVector)
            WHERE r.roomId IN $ids AND NOT r:Document AND NOT r:Chunk
            RETURN r.roomId AS id, r.contentHash AS hash, r.modelVersion AS model
            """;
    static final String CANDIDATES = """
            MATCH (r:RoomVector)
            WHERE r.roomId IN $ids AND r.modelVersion = $model AND NOT r:Document AND NOT r:Chunk
            RETURN r.roomId AS id, r.embedding AS embedding
            """;
    static final String UPSERT = """
            UNWIND $rows AS row
            MERGE (r:RoomVector {roomId: row.id})
            WITH r, row WHERE NOT r:Document AND NOT r:Chunk
            SET r.contentHash = row.hash, r.embedding = row.embedding, r.modelVersion = row.model,
                r.indexedAt = datetime()
            RETURN count(r) AS updated
            """;
    static final String PRUNE = """
            MATCH (r:RoomVector)
            WHERE NOT r:Document AND NOT r:Chunk AND NOT r.roomId IN $ids
            DELETE r
            """;
    private static final TransactionConfig TX_TIMEOUT = TransactionConfig.builder().withTimeout(Duration.ofSeconds(5)).build();
    private final Driver driver;
    private final String database;
    private boolean initialized;
    private boolean leaseInitialized;

    RoomVectorStore(Driver driver, @Value("${app.ai.neo4j.database}") String database) {
        this.driver = driver;
        this.database = database;
    }

    public synchronized void ensureSchema() {
        if (initialized) return;
        execute(AccessMode.WRITE, tx -> tx.run(ROOM_CONSTRAINT).consume());
        checkUnique("RoomVector", "roomId");
        execute(AccessMode.WRITE, tx -> tx.run(ROOM_INDEX).consume());
        execute(AccessMode.READ, tx -> {
            var result = tx.run(VECTOR_SCHEMA).list();
            if (result.size() != 1) throw unavailable();
            var row = result.getFirst();
            var config = row.get("config");
            if (!List.of("RoomVector").equals(row.get("labels").asList(org.neo4j.driver.Value::asString))
                    || !List.of("embedding").equals(row.get("properties").asList(org.neo4j.driver.Value::asString))
                    || config.get("vector.dimensions").asInt(0) != RoomEmbeddingClient.DIMENSION
                    || !"cosine".equalsIgnoreCase(config.get("vector.similarity_function").asString(null))
                    || "FAILED".equals(row.get("state").asString())) throw unavailable();
            return true;
        });
        initialized = true;
    }

    public String acquireLease(Duration ttl) {
        ensureLeaseSchema();
        String token = UUID.randomUUID().toString();
        long acquired = execute(AccessMode.WRITE, tx -> tx.run(ACQUIRE_LEASE,
                Map.of("token", token, "ttl", ttl.toMillis())).single().get("matched").asLong());
        return acquired == 1 ? token : null;
    }

    private synchronized void ensureLeaseSchema() {
        if (leaseInitialized) return;
        execute(AccessMode.WRITE, tx -> tx.run(LEASE_CONSTRAINT).consume());
        checkUnique("RoomVectorSync", "name");
        leaseInitialized = true;
    }

    private void checkUnique(String label, String property) {
        long count = execute(AccessMode.READ, tx -> tx.run(UNIQUE_SCHEMA, Map.of("label", label, "property", property))
                .single().get("matched").asLong());
        if (count == 0) throw unavailable();
    }

    public void releaseLease(String token) {
        execute(AccessMode.WRITE, tx -> tx.run(RELEASE_LEASE, Map.of("token", token)).consume());
    }

    private static void requireLease(Transaction tx, String token) {
        if (tx.run(CHECK_LEASE, Map.of("token", token)).single().get("matched").asLong() != 1) {
            throw new AiException(HttpStatus.SERVICE_UNAVAILABLE, "ROOM_SYNC_LEASE_LOST", "Quyền đồng bộ phòng đã hết hạn.");
        }
    }

    public record Metadata(String hash, String model) {}
    public record Vector(String id, String hash, String model, List<Double> embedding) {}
    public record Candidate(String id, List<Double> embedding) {}

    public Map<String, Metadata> metadata(List<String> ids) {
        return execute(AccessMode.READ, tx -> tx.run(METADATA, Map.of("ids", ids)).list().stream()
                .collect(Collectors.toMap(row -> row.get("id").asString(),
                        row -> new Metadata(row.get("hash").asString(null), row.get("model").asString(null)))));
    }

    public List<Candidate> candidates(List<String> ids, String model) {
        if (ids.isEmpty()) return List.of();
        return execute(AccessMode.READ, tx -> tx.run(CANDIDATES, Map.of("ids", ids, "model", model))
                .list(RoomVectorStore::candidate));
    }

    private static Candidate candidate(Record row) {
        var value = row.get("embedding");
        if (value.isNull() || value.size() != RoomEmbeddingClient.DIMENSION) throw unavailable();
        return new Candidate(row.get("id").asString(), value.asList(org.neo4j.driver.Value::asDouble));
    }

    public void upsert(String lease, List<Vector> vectors) {
        if (vectors.isEmpty()) return;
        var rows = vectors.stream().map(vector -> Map.of("id", vector.id(), "hash", vector.hash(),
                "model", vector.model(), "embedding", vector.embedding())).toList();
        execute(AccessMode.WRITE, tx -> {
            requireLease(tx, lease);
            long count = tx.run(UPSERT, Map.of("rows", rows)).single().get("updated").asLong();
            if (count != rows.size()) throw unavailable();
            return count;
        });
    }

    public void prune(String lease, List<String> ids) {
        if (ids.isEmpty()) throw new IllegalArgumentException("An empty snapshot cannot prune the room index");
        execute(AccessMode.WRITE, tx -> {
            requireLease(tx, lease);
            return tx.run(PRUNE, Map.of("ids", ids)).consume();
        });
    }

    private <T> T execute(AccessMode mode, Function<Transaction, T> work) {
        var config = SessionConfig.builder().withDatabase(database).withDefaultAccessMode(mode).build();
        try (var session = driver.session(config); var tx = session.beginTransaction(TX_TIMEOUT)) {
            T result = work.apply(tx);
            tx.commit();
            return result;
        } catch (Neo4jException | IllegalStateException ex) {
            throw unavailable();
        }
    }

    public static AiException unavailable() {
        return new AiException(HttpStatus.SERVICE_UNAVAILABLE, "ROOM_VECTOR_STORE_UNAVAILABLE",
                "Kho vector phòng hiện không khả dụng.");
    }
}
