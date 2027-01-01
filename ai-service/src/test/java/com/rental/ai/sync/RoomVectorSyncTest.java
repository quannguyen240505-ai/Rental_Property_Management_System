package com.rental.ai.sync;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.rental.ai.exception.AiException;
import com.rental.ai.exception.RoomSnapshotFailure;
import com.rental.ai.integration.RoomEmbeddingClient;
import com.rental.ai.integration.RoomSnapshotClient;
import com.rental.ai.repository.RoomVectorStore;
import com.rental.ai.util.RoomJson;
import com.rental.ai.util.RoomText;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RoomVectorSyncTest {
    private final RoomSnapshotClient source = mock(RoomSnapshotClient.class);
    private final RoomEmbeddingClient embeddings = mock(RoomEmbeddingClient.class);
    private final RoomVectorStore store = mock(RoomVectorStore.class);
    private final RoomVectorSync sync = new RoomVectorSync(source, embeddings, store, 120000);
    private static final String MODEL = "e5-room-v1";
    private static final String LEASE = "fixture-lease";

    @BeforeEach
    void configure() {
        when(store.acquireLease(Duration.ofSeconds(140))).thenReturn(LEASE);
        when(embeddings.modelVersion()).thenReturn(MODEL);
    }

    @Test
    void normalizesUnicodeAndStripsSensitiveContentAndIdsFromHashedText() {
        String id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
        var one = RoomText.snapshot(snapshot(List.of(row(id, "Phòng   gác",
                "Máy lạnh 0912 345 678\nKhách thuê: Tên riêng\nLiên hệ: someone@example.test")))).getFirst();
        var two = RoomText.snapshot(snapshot(List.of(row(UUID.randomUUID().toString(), "Phòng gác", "Máy lạnh")))).getFirst();
        assertThat(one.title()).isEqualTo("Phòng gác");
        assertThat(one.description()).isEqualTo("Máy lạnh");
        assertThat(one.contentHash()).isEqualTo(two.contentHash()).matches("[a-f0-9]{64}");
        assertThat(RoomText.snapshot(snapshot(List.of(row(id, "Phòng gác", "Có máy lạnh")))).getFirst().contentHash())
                .isNotEqualTo(one.contentHash());
    }

    @Test
    void rejectsDuplicateIdsMissingRoomsBareEmptyAndOversizedSnapshot() {
        String id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
        assertThatThrownBy(() -> RoomText.snapshot(snapshot(List.of(row(id, "Phòng", "Có gác"),
                row(id.toUpperCase(), "Phòng", "Có gác"))))).isInstanceOf(RoomSnapshotFailure.class);
        assertThatThrownBy(() -> RoomText.snapshot(RoomJson.MAPPER.readTree("{}")))
                .isInstanceOf(RoomSnapshotFailure.class);
        assertThatThrownBy(() -> RoomText.snapshot(RoomJson.MAPPER.readTree("[]")))
                .isInstanceOf(RoomSnapshotFailure.class);
        assertThatThrownBy(() -> RoomText.snapshot(RoomJson.MAPPER.readTree(
                "{\"rooms\":[" + "null,".repeat(5_000) + "null]}")))
                .isInstanceOf(RoomSnapshotFailure.class);
        assertThat(RoomText.snapshot(RoomJson.MAPPER.readTree("{\"rooms\":[]}"))).isEmpty();
    }

    @Test
    void reembedsOnlyNewChangedOrDifferentModelBeforePruning() {
        RoomText unchanged = room(), changed = room(), newRoom = room(), oldModel = room();
        var ids = List.of(unchanged.roomId(), changed.roomId(), newRoom.roomId(), oldModel.roomId());
        when(source.read()).thenReturn(List.of(unchanged, changed, newRoom, oldModel));
        when(store.metadata(ids)).thenReturn(Map.of(
                unchanged.roomId(), new RoomVectorStore.Metadata(unchanged.contentHash(), MODEL),
                changed.roomId(), new RoomVectorStore.Metadata("old-hash", MODEL),
                oldModel.roomId(), new RoomVectorStore.Metadata(oldModel.contentHash(), "old-model")));
        when(embeddings.passage(any())).thenReturn(List.of(1.0));

        assertThat(sync.sync()).isEqualTo(RoomVectorSync.Outcome.COMPLETE);
        verify(embeddings, never()).passage(unchanged);
        verify(embeddings).passage(changed);
        verify(embeddings).passage(oldModel);
        verify(embeddings).passage(newRoom);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<RoomVectorStore.Vector>> rows = ArgumentCaptor.forClass(List.class);
        var order = inOrder(store);
        order.verify(store).upsert(eq(LEASE), rows.capture());
        order.verify(store).prune(LEASE, ids);
        order.verify(store).releaseLease(LEASE);
        assertThat(rows.getValue()).extracting(RoomVectorStore.Vector::id)
                .containsExactly(changed.roomId(), newRoom.roomId(), oldModel.roomId());
    }

    @Test
    void doesNotPruneWhenLaterBatchFailsAfterEarlierUpserts() {
        var rooms = new ArrayList<RoomText>();
        for (int i = 0; i < 17; i++) rooms.add(room());
        when(source.read()).thenReturn(rooms);
        when(store.metadata(anyList())).thenReturn(Map.of());
        when(embeddings.passage(any())).thenReturn(List.of(1.0));
        when(embeddings.passage(rooms.getLast())).thenThrow(
                new AiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "ROOM_EMBEDDING_UNAVAILABLE", "fixture"));

        assertThat(sync.sync()).isEqualTo(RoomVectorSync.Outcome.FAILED);
        verify(store).upsert(eq(LEASE), argThat(rows -> rows.size() == 16));
        verify(store, never()).prune(anyString(), anyList());
        verify(store).releaseLease(LEASE);
    }

    @Test
    void protectsGraphForInvalidAndEmptySnapshotsOrLeaseAcquiredElsewhere() {
        when(source.read()).thenThrow(new RoomSnapshotFailure("INVALID_PROPERTY_SNAPSHOT")).thenReturn(List.of());
        assertThat(sync.sync()).isEqualTo(RoomVectorSync.Outcome.FAILED);
        assertThat(sync.sync()).isEqualTo(RoomVectorSync.Outcome.EMPTY_PROTECTED);
        when(store.acquireLease(any())).thenReturn(null);
        assertThat(sync.sync()).isEqualTo(RoomVectorSync.Outcome.ALREADY_RUNNING);
        verify(source, times(2)).read();
        verify(store, never()).ensureSchema();
        verify(store, never()).upsert(anyString(), anyList());
        verify(store, never()).prune(anyString(), anyList());
    }

    @Test
    void rejectsSecondRunWhileSourceIsInProgress() throws Exception {
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(source.read()).thenAnswer(call -> {
            entered.countDown();
            if (!finish.await(4, TimeUnit.SECONDS)) fail("Sync did not resume");
            return List.of();
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            var first = executor.submit(sync::sync);
            try {
                assertThat(entered.await(4, TimeUnit.SECONDS)).isTrue();
                assertThat(sync.sync()).isEqualTo(RoomVectorSync.Outcome.ALREADY_RUNNING);
            } finally {
                finish.countDown();
            }
            assertThat(first.get(4, TimeUnit.SECONDS)).isEqualTo(RoomVectorSync.Outcome.EMPTY_PROTECTED);
        }
        verify(source).read();
    }

    private static RoomText room() {
        return new RoomText(UUID.randomUUID().toString(), "Phòng gác", "Minh An", "Quy Nhơn", "M304", "Có gác");
    }

    private static Map<String, String> row(String id, String title, String description) {
        return Map.of("roomId", id, "title", title, "description", description,
                "propertyName", "Minh An", "address", "Quy Nhơn", "code", "M304");
    }

    private static tools.jackson.databind.JsonNode snapshot(List<Map<String, String>> rows) {
        return RoomJson.MAPPER.valueToTree(Map.of("rooms", rows));
    }
}
