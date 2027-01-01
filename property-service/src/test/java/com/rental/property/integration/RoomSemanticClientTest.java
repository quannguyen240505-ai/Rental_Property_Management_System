package com.rental.property.integration;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RoomSemanticClientTest {
    private static final UUID ROOM = UUID.fromString("10000000-0000-4000-8000-000000000001");
    private static final String EMPTY = "{\"matches\":[]}";

    @Test void verifiesGrantCacheFallbackAndAiResponseValidation() throws IOException {
        try (var fixture = new Fixture(1500)) {
            assertThat(fixture.search()).hasValue(List.of());
            assertThat(fixture.search()).hasValue(List.of());
            assertThat(fixture.grants.get()).isEqualTo(1);
            assertThat(fixture.grantBody.get()).contains("grant_type=client_credentials", "audience=ai-service",
                    "scope=ai.rooms.search");
            assertThat(fixture.searchBody.get()).contains(ROOM.toString(), "\"topK\":30").doesNotContain("local-fixture");

            for (int status : new int[] {401, 403, 429, 503}) {
                int attempts = fixture.calls.get();
                int grants = fixture.grants.get();
                fixture.status.set(status);
                assertThat(fixture.search()).isEmpty();
                assertThat(fixture.calls.get()).isEqualTo(attempts + 1);
                fixture.status.set(200);
                assertThat(fixture.search()).hasValue(List.of());
                assertThat(fixture.grants.get()).isEqualTo(grants + (status == 401 || status == 403 ? 1 : 0));
            }

            for (String malformed : List.of("broken", "{}",
                    matches(match(ROOM, "0.8"), match(ROOM, "0.9")),
                    matches(match(UUID.randomUUID(), "0.9")), matches(match(ROOM, "1e999")),
                    matches(match(ROOM, "\"0.97\"")), matches(match(ROOM, "1.1")),
                    matches(match(ROOM, "-1e-999")), matches(match(ROOM, "1.00000000000000000001")))) {
                fixture.body.set(malformed);
                assertThat(fixture.search()).isEmpty();
            }
            fixture.body.set(matches(match(ROOM, "0.91")));
            assertThat(fixture.search()).hasValue(List.of(ROOM));
        }
    }

    @Test void handlesTimeoutAndDoesNotSendOversizedEligibility() throws IOException {
        try (var fixture = new Fixture(250)) {
            var oversized = java.util.stream.IntStream.range(0, 1001).mapToObj(i -> UUID.randomUUID()).toList();
            assertThat(fixture.client.search("gác", oversized)).isEmpty();
            assertThat(fixture.grants.get()).isZero();
            fixture.status.set(504);
            long start = System.nanoTime();
            assertThat(fixture.search()).isEmpty();
            assertThat(java.time.Duration.ofNanos(System.nanoTime() - start)).isLessThan(java.time.Duration.ofSeconds(1));
        }
    }

    @Test void handlesConnectionRefused() throws IOException {
        try (var fixture = new Fixture(1500)) {
            int unusedPort;
            try (var probe = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
                unusedPort = probe.getLocalPort();
            }
            String authBase = "http://127.0.0.1:" + fixture.server.getAddress().getPort();
            var client = new RoomSemanticClient("http://127.0.0.1:" + unusedPort, authBase, "local-fixture", 30, 1500);
            try {
                assertThat(client.search("gác", List.of(ROOM))).isEmpty();
                assertThat(fixture.grants.get()).isEqualTo(1);
            } finally {
                client.shutdown();
            }
        }
    }

    private static String match(UUID room, String score) {
        return "{\"roomId\":\"" + room + "\",\"score\":" + score + "}";
    }

    private static String matches(String... matches) {
        return "{\"matches\":[" + String.join(",", matches) + "]}";
    }

    private static final class Fixture implements AutoCloseable {
        final HttpServer server;
        final RoomSemanticClient client;
        final java.util.concurrent.ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger grants = new AtomicInteger();
        final AtomicInteger status = new AtomicInteger(200);
        final AtomicReference<String> body = new AtomicReference<>(EMPTY);
        final AtomicReference<String> grantBody = new AtomicReference<>();
        final AtomicReference<String> searchBody = new AtomicReference<>();

        Fixture(long budget) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(threads);
            server.createContext("/oauth2/token", ex -> {
                grantBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                int sequence = grants.incrementAndGet();
                reply(ex, 200, "{\"access_token\":\"fixture-" + sequence
                        + "\",\"token_type\":\"Bearer\",\"scope\":\"ai.rooms.search\",\"expires_in\":300}");
            });
            server.createContext("/internal/ai/rooms/search", ex -> {
                calls.incrementAndGet();
                searchBody.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                if (status.get() == 504) {
                    try { Thread.sleep(1500); }
                    catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
                reply(ex, status.get(), body.get());
            });
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            client = new RoomSemanticClient(base, base, "local-fixture", 30, budget);
        }

        java.util.Optional<List<UUID>> search() { return client.search("gác", List.of(ROOM)); }

        @Override public void close() {
            client.shutdown();
            server.stop(0);
            threads.shutdownNow();
        }

        private static void reply(HttpExchange exchange, int status, String body) throws IOException {
            try (exchange) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        }
    }
}
