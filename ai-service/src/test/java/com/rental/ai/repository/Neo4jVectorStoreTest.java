package com.rental.ai.repository;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import com.rental.ai.dto.Chunk;
import com.rental.ai.exception.AiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.Transaction;
import org.neo4j.driver.TransactionConfig;
import org.neo4j.driver.Values;
import org.neo4j.driver.exceptions.ServiceUnavailableException;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Neo4jVectorStoreTest {
    private static final List<Double> EMBEDDING = Collections.nCopies(384, 1.0 / Math.sqrt(384));
    private static final Map<String, Object> INDEX_PARAMETER = Map.of("indexName", Neo4jVectorStore.INDEX_NAME);
    private final Driver driver = mock(Driver.class);
    private final Session session = mock(Session.class);
    private final Transaction transaction = mock(Transaction.class);
    private final Neo4jVectorStore store = new Neo4jVectorStore(driver, "neo4j");

    @Test
    void checksIndexAndMapsOrderedResultsUsingParameters() {
        indexState("ONLINE");
        var results = mock(Result.class);
        when(transaction.run(eq(Neo4jVectorStore.NEAREST_QUERY), anyMap())).thenReturn(results);
        when(results.list(any())).thenAnswer(call -> {
            Function<Record, Chunk> map = call.getArgument(0);
            return List.of(map.apply(chunkRecord("001", 0.95)), map.apply(chunkRecord("002", 0.90)));
        });

        List<Chunk> chunks = store.findNearest(EMBEDDING, 5);
        assertThat(chunks).extracting(Chunk::score).containsExactly(0.95, 0.90);
        assertThat(chunks.getFirst()).isEqualTo(new Chunk(
                "001", "Nội dung", 1, "Tiêu đề", "room-booking.md", 0.95));
        assertThat(Neo4jVectorStore.NEAREST_QUERY).contains("ORDER BY score DESC");
        verify(transaction).run(Neo4jVectorStore.NEAREST_QUERY,
                Map.of("indexName", Neo4jVectorStore.INDEX_NAME, "topK", 5, "embedding", EMBEDDING));
        verify(transaction).commit();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "POPULATING", "FAILED"})
    void skipsVectorQueryWhenIndexIsAbsentOrNotOnline(String state) {
        indexState(state);
        assertUnavailable("AI_VECTOR_INDEX_UNAVAILABLE");
        verify(transaction, never()).run(eq(Neo4jVectorStore.NEAREST_QUERY), anyMap());
    }

    @Test
    void mapsNeo4jOutageTo503() {
        when(driver.session(any(SessionConfig.class))).thenThrow(new ServiceUnavailableException("fixture outage"));
        assertUnavailable("AI_NEO4J_UNAVAILABLE");
    }

    private void indexState(String state) {
        when(driver.session(any(SessionConfig.class))).thenReturn(session);
        when(session.beginTransaction(any(TransactionConfig.class))).thenReturn(transaction);
        var row = mock(Record.class);
        when(row.get("state")).thenReturn(Values.value(state));
        var result = mock(Result.class);
        when(result.hasNext()).thenReturn(!state.isEmpty());
        when(result.single()).thenReturn(row);
        when(transaction.run(Neo4jVectorStore.INDEX_STATE_QUERY, INDEX_PARAMETER)).thenReturn(result);
    }

    private static Record chunkRecord(String id, double score) {
        var row = mock(Record.class);
        when(row.get("chunkId")).thenReturn(Values.value(id));
        when(row.get("content")).thenReturn(Values.value("Nội dung"));
        when(row.get("chunkIndex")).thenReturn(Values.value(1));
        when(row.get("title")).thenReturn(Values.value("Tiêu đề"));
        when(row.get("source")).thenReturn(Values.value("room-booking.md"));
        when(row.get("score")).thenReturn(Values.value(score));
        return row;
    }

    private void assertUnavailable(String code) {
        assertThatThrownBy(() -> store.findNearest(EMBEDDING, 5))
                .isInstanceOfSatisfying(AiException.class, error -> {
                    assertThat(error.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(error.code()).isEqualTo(code);
                });
    }
}
