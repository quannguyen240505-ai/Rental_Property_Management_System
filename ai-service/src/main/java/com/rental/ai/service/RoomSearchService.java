package com.rental.ai.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.rental.ai.exception.AiException;
import com.rental.ai.integration.RoomEmbeddingClient;
import com.rental.ai.repository.RoomVectorStore;
import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class RoomSearchService {
    private final RoomEmbeddingClient embeddings;
    private final RoomVectorStore store;
    private final ThreadPoolExecutor workers;
    private final double threshold;

    RoomSearchService(RoomEmbeddingClient embeddings, RoomVectorStore store,
            @Value("${app.ai.rooms.threshold}") double threshold,
            @Value("${app.ai.rooms.search-concurrency}") int concurrency) {
        if (!Double.isFinite(threshold) || threshold < 0 || threshold > 1 || concurrency < 1 || concurrency > 2) {
            throw new IllegalStateException("Room search threshold must be 0..1 and concurrency must be 1..2");
        }
        this.embeddings = embeddings;
        this.store = store;
        this.threshold = threshold;
        workers = new ThreadPoolExecutor(concurrency, concurrency, 0L, TimeUnit.MILLISECONDS,
                new SynchronousQueue<>(), Thread.ofPlatform().name("room-search-", 0).daemon().factory());
    }

    public record Match(String roomId, double score) {}

    public List<Match> search(String query, List<String> eligibleIds, int topK) {
        if (eligibleIds.isEmpty()) return List.of();
        Future<List<Match>> request;
        try {
            request = workers.submit(() -> score(query, eligibleIds, topK));
        } catch (RejectedExecutionException unavailable) {
            throw new AiException(HttpStatus.TOO_MANY_REQUESTS, "ROOM_SEARCH_BUSY", "Tìm phòng đang bận.");
        }

        try {
            return request.get(15, TimeUnit.SECONDS);
        } catch (TimeoutException ex) {
            request.cancel(true);
            throw new AiException(HttpStatus.SERVICE_UNAVAILABLE, "ROOM_SEARCH_TIMEOUT", "Tìm phòng vượt thời gian xử lý.");
        } catch (InterruptedException ex) {
            request.cancel(true);
            Thread.currentThread().interrupt();
            throw new AiException(HttpStatus.SERVICE_UNAVAILABLE, "ROOM_SEARCH_UNAVAILABLE", "Tìm phòng bị gián đoạn.");
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof AiException failure) throw failure;
            throw new AiException(HttpStatus.SERVICE_UNAVAILABLE, "ROOM_SEARCH_UNAVAILABLE", "Tìm phòng hiện không khả dụng.");
        }
    }

    private List<Match> score(String query, List<String> eligibleIds, int topK) {
        var candidates = store.candidates(eligibleIds, embeddings.modelVersion());
        if (candidates.isEmpty()) return List.of();
        Set<String> eligible = Set.copyOf(eligibleIds);
        var seen = new HashSet<String>();
        var queryVector = embeddings.query(query);
        var matches = new ArrayList<Match>();
        for (var candidate : candidates) {
            if (!eligible.contains(candidate.id()) || !seen.add(candidate.id())) continue;
            if (!RoomEmbeddingClient.isUnitVector(candidate.embedding())) throw RoomVectorStore.unavailable();
            double dot = 0;
            for (int i = 0; i < RoomEmbeddingClient.DIMENSION; i++) {
                dot += queryVector.get(i) * candidate.embedding().get(i);
            }
            double score = (1.0 + Math.clamp(dot, -1.0, 1.0)) / 2.0;
            if (score >= threshold) matches.add(new Match(candidate.id(), score));
        }
        return matches.stream().sorted(Comparator.comparingDouble(Match::score).reversed().thenComparing(Match::roomId))
                .limit(topK).toList();
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }
}
