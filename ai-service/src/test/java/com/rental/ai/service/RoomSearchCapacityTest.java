package com.rental.ai.service;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.rental.ai.exception.AiException;
import com.rental.ai.integration.RoomEmbeddingClient;
import com.rental.ai.repository.RoomVectorStore;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RoomSearchCapacityTest {
    @Test
    void rejectsOverCapacityWithoutEnqueuingAnotherStoreRead() throws Exception {
        var embeddings = mock(RoomEmbeddingClient.class);
        var store = mock(RoomVectorStore.class);
        when(embeddings.modelVersion()).thenReturn("fixture");
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        List<String> eligible = List.of("11111111-1111-4111-8111-111111111111");
        when(store.candidates(eligible, "fixture")).thenAnswer(call -> {
            entered.countDown();
            if (!finish.await(4, TimeUnit.SECONDS)) fail("Search did not resume");
            return List.of();
        });
        var search = new RoomSearchService(embeddings, store, 0.0, 1);
        try (var caller = Executors.newSingleThreadExecutor()) {
            var first = caller.submit(() -> search.search("phòng", eligible, 1));
            try {
                assertThat(entered.await(4, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> search.search("phòng", eligible, 1))
                        .isInstanceOfSatisfying(AiException.class, error ->
                                assertThat(error.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
            } finally {
                finish.countDown();
            }
            assertThat(first.get(4, TimeUnit.SECONDS)).isEmpty();
        } finally {
            search.shutdown();
        }
        verify(store, times(1)).candidates(eligible, "fixture");
        verify(embeddings, never()).query(anyString());
    }
}
