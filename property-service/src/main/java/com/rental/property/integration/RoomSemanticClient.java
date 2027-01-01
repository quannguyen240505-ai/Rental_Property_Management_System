package com.rental.property.integration;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import static com.rental.property.integration.PropertyWorkloadTokenClient.Client.ROOM_SEARCH;

@Component
public class RoomSemanticClient {
    public static final int MAX_ELIGIBLE = 1000;
    private static final Pattern UUID_FORMAT = Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private final URI endpoint;
    private final PropertyWorkloadHttp http = new PropertyWorkloadHttp();
    private final PropertyWorkloadTokenClient tokens;
    private final Duration budget;
    private final int topK;
    private final ThreadPoolExecutor workers;

    RoomSemanticClient(@Value("${property.room-search.ai-base-url}") String aiBase,
            @Value("${property.room-search.auth-base-url}") String authBase,
            @Value("${property.room-search.client-secret}") String secret,
            @Value("${property.room-search.top-k}") int topK,
            @Value("${property.room-search.budget-ms}") long budgetMs) {
        if (topK < 1 || topK > 50 || budgetMs < 100 || budgetMs > 5_000) {
            throw new IllegalStateException("Room semantic topK must be 1..50 and budget must be 100..5000 ms");
        }
        this.topK = topK;
        this.budget = Duration.ofMillis(budgetMs);
        this.tokens = secret.isBlank() ? null
                : new PropertyWorkloadTokenClient(authBase, Map.of(ROOM_SEARCH, secret), http, Clock.systemUTC());
        this.endpoint = tokens == null ? null : PropertyWorkloadHttp.baseUri(aiBase).resolve("/internal/ai/rooms/search");
        workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, new SynchronousQueue<>(),
                Thread.ofPlatform().daemon().name("room-semantic-", 0).factory());
    }

    // Empty Optional is an unavailable branch. A present empty list is a successful retrieval.
    public Optional<List<UUID>> search(String query, List<UUID> eligible) {
        if (tokens == null || eligible.isEmpty() || eligible.size() > MAX_ELIGIBLE) return Optional.empty();
        java.util.concurrent.Future<List<UUID>> pending;
        try {
            pending = workers.submit(() -> retrieve(query, eligible));
        } catch (RejectedExecutionException ex) {
            return Optional.empty();
        }
        try {
            return Optional.of(pending.get(budget.toMillis(), TimeUnit.MILLISECONDS));
        } catch (InterruptedException ex) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (TimeoutException ex) {
            pending.cancel(true);
            return Optional.empty();
        } catch (ExecutionException ex) {
            return Optional.empty();
        }
    }

    private List<UUID> retrieve(String query, List<UUID> eligible) {
        String token = tokens.token(ROOM_SEARCH);
        if (Thread.currentThread().isInterrupted()) throw rejected();
        var request = HttpRequest.newBuilder(endpoint).timeout(budget)
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("query", query, "eligibleRoomIds", eligible, "topK", topK)))).build();
        var response = http.send(request, 16 * 1024);
        if (response.status() == 401 || response.status() == 403) tokens.invalidate(ROOM_SEARCH, token);
        if (response.status() != 200) throw rejected();

        var root = JSON.readTree(response.body());
        if (root == null || !root.isObject() || root.size() != 1) throw rejected();
        var matches = root.path("matches");
        if (!matches.isArray() || matches.size() > topK) throw rejected();
        record Match(UUID id, double score) {}
        var allowed = new HashSet<>(eligible);
        var seen = new HashSet<UUID>();
        var result = new ArrayList<Match>();
        for (var match : matches) {
            if (!match.isObject() || match.size() != 2) throw rejected();
            var room = match.path("roomId");
            var score = match.path("score");
            if (!room.isString() || !UUID_FORMAT.matcher(room.asString()).matches() || !score.isNumber()) throw rejected();
            UUID id = UUID.fromString(room.asString());
            double value = score.doubleValue();
            if (!allowed.contains(id) || !seen.add(id) || !Double.isFinite(value)) throw rejected();
            BigDecimal precise = score.decimalValue();
            if (precise.signum() < 0 || precise.compareTo(BigDecimal.ONE) > 0) throw rejected();
            result.add(new Match(id, value));
        }
        return result.stream().sorted(Comparator.comparingDouble(Match::score).reversed()
                        .thenComparing(match -> match.id().toString()))
                .map(Match::id).toList();
    }

    private static PropertyWorkloadHttp.Failure rejected() {
        return new PropertyWorkloadHttp.Failure("ROOM_SEMANTIC_RESPONSE_REJECTED");
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }
}
