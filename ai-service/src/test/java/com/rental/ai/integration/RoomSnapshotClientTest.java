package com.rental.ai.integration;

import com.rental.ai.util.RoomText;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class RoomSnapshotClientTest {
    @Test
    void acceptsCompleteSnapshotReusesTokenAndDoesNotRetryRejectedCall() throws IOException {
        var grants = new AtomicInteger();
        var requests = new AtomicInteger();
        var authHeader = new AtomicReference<String>();
        var grantBody = new AtomicReference<String>();
        var mode = new AtomicInteger(200);
        var id = UUID.randomUUID().toString();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth2/token", exchange -> {
            grants.incrementAndGet();
            grantBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, """
                    {"access_token":"header.fixture.signature","token_type":"Bearer",
                     "expires_in":120,"scope":"property.rooms.search-snapshot.read"}
                    """);
        });
        server.createContext("/internal/rooms/search-snapshot", exchange -> {
            requests.incrementAndGet();
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, mode.get(), """
                    {"rooms":[{"roomId":"%s","code":"A101","title":"Có gác","description":null,
                               "propertyName":"Minh An","address":null,"phone":"0912345678"}]}
                    """.formatted(id));
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var client = new RoomSnapshotClient(new RoomHttp(), base, base, "qa-fixture", Clock.systemUTC());
            assertThat(client.read()).extracting(RoomText::roomId).containsExactly(id);
            assertThat(client.read()).hasSize(1);
            assertThat(grants.get()).isEqualTo(1);
            assertThat(grantBody.get()).isEqualTo(
                    "grant_type=client_credentials&audience=property-service&scope=property.rooms.search-snapshot.read");
            assertThat(authHeader.get()).isEqualTo("Bearer header.fixture.signature");

            mode.set(401);
            assertThatThrownBy(client::read).hasMessage("PROPERTY_SNAPSHOT_AUTH_REJECTED");
            assertThat(requests.get()).isEqualTo(3);
            assertThat(grants.get()).isEqualTo(1);
            mode.set(200);
            assertThat(client.read()).hasSize(1);
            assertThat(grants.get()).isEqualTo(2);
            mode.set(503);
            assertThatThrownBy(client::read).hasMessage("PROPERTY_SNAPSHOT_UNAVAILABLE");
        } finally {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); }
    }
}
