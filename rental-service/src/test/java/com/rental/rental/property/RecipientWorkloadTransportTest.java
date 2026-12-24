package com.rental.rental.property;
import com.rental.rental.integration.RentalWorkloadHttpClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
class RecipientWorkloadTransportTest {
    private HttpServer server;
    private String base;
    private RentalWorkloadHttpClient http;
    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        base = "http://127.0.0.1:"
                + server.getAddress().getPort();
        http = new RentalWorkloadHttpClient(
                JsonMapper.builder().build());
    }
    @AfterEach
    void cleanup() {
        if (server != null) {
            server.stop(0);
        }
    }
    private void respond(
            HttpExchange exchange,
            int status,
            String body) throws IOException {
        byte[] data = body.getBytes(
                StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(
                "Content-Type",
                "application/json");
        exchange.sendResponseHeaders(
                status, data.length);
        try (var out = exchange.getResponseBody()) {
            out.write(data);
        }
    }
    private WorkloadTokenClient tokens(String secret) {
        return new WorkloadTokenClient(
                http,
                base + "/oauth2/token",
                "rental-property-lookup",
                secret);
    }
    private HttpInternalPropertyRoomLookup lookup() {
        return new HttpInternalPropertyRoomLookup(
                http, base, tokens("test-secret"));
    }
    private String tokenBody(
            String token,
            String scope) {
        return """
                {
                  "access_token":"%s",
                  "token_type":"Bearer",
                  "expires_in":300,
                  "scope":"%s"
                }
                """.formatted(token, scope);
    }
    @Test
    void encodedCredentialsMatchAuthContract() {
        var captured = new AtomicReference<String>();
        server.createContext("/oauth2/token", exchange -> {
            String header = exchange.getRequestHeaders()
                    .getFirst("Authorization");
            captured.set(new String(
                    Base64.getDecoder().decode(
                            header.substring(6)),
                    StandardCharsets.UTF_8));
            respond(exchange, 200,
                    tokenBody("access", "property.rooms.read"));
        });
        assertEquals(
                "access",
                tokens("test:+ secret").getAccessToken());
        assertEquals(
                "rental-property-lookup:test%3A%2B+secret",
                captured.get());
    }
    @Test
    void wrongGrantedScopeFailsClosed() {
        server.createContext("/oauth2/token", exchange ->
                respond(exchange, 200,
                        tokenBody("access",
                                "property.rooms.write")));
        var failure = assertThrows(
                ResponseStatusException.class,
                () -> tokens("test-secret").getAccessToken());
        assertEquals(
                503, failure.getStatusCode().value());
    }
    @Test
    void roomLookupRefreshesTokenAfter401() {
        UUID room = UUID.randomUUID();
        var tokenCalls = new AtomicInteger();
        var roomCalls = new AtomicInteger();
        server.createContext("/oauth2/token", exchange -> {
            int number = tokenCalls.incrementAndGet();
            respond(exchange, 200,
                    tokenBody(
                            "access-" + number,
                            "property.rooms.read"));
        });
        server.createContext(
                "/internal/properties/", exchange -> {
                    int number =
                            roomCalls.incrementAndGet();
                    if (number == 1) {
                        respond(exchange, 401, "{}");
                        return;
                    }
                    String token =
                            exchange.getRequestHeaders()
                                    .getFirst("Authorization");
                    if (!"Bearer access-2".equals(token)) {
                        respond(exchange, 403, "{}");
                        return;
                    }
                    respond(exchange, 200,
                            "[\"" + room + "\"]");
                });
        assertEquals(
                List.of(room),
                lookup().getRoomIds(UUID.randomUUID()));
        assertEquals(2, tokenCalls.get());
        assertEquals(2, roomCalls.get());
    }
    @Test
    void repeated401StopsAfterOneRefresh() {
        var tokenCalls = new AtomicInteger();
        var roomCalls = new AtomicInteger();
        server.createContext("/oauth2/token", exchange -> {
            int number = tokenCalls.incrementAndGet();
            respond(exchange, 200,
                    tokenBody(
                            "access-" + number,
                            "property.rooms.read"));
        });
        server.createContext(
                "/internal/properties/", exchange -> {
                    roomCalls.incrementAndGet();
                    respond(exchange, 401, "{}");
                });
        var failure = assertThrows(
                ResponseStatusException.class,
                () -> lookup().getRoomIds(UUID.randomUUID()));
        assertEquals(503, failure.getStatusCode().value());
        assertEquals(2, tokenCalls.get());
        assertEquals(2, roomCalls.get());
    }
    @Test
    void propertyRedirectIsNotFollowed() {
        var redirected = new AtomicInteger();
        server.createContext("/oauth2/token", exchange ->
                respond(exchange, 200,
                        tokenBody(
                                "access",
                                "property.rooms.read")));
        server.createContext(
                "/internal/properties/", exchange -> {
                    exchange.getResponseHeaders().set(
                            "Location",
                            base + "/redirect-target");
                    respond(exchange, 302, "{}");
                });
        server.createContext(
                "/redirect-target", exchange -> {
                    redirected.incrementAndGet();
                    respond(exchange, 200, "[]");
                });
        var failure = assertThrows(
                ResponseStatusException.class,
                () -> lookup().getRoomIds(UUID.randomUUID()));
        assertEquals(503, failure.getStatusCode().value());
        assertEquals(0, redirected.get());
    }
    @Test
    void oversizedPropertyResponseFailsClosed() {
        server.createContext("/oauth2/token", exchange ->
                respond(exchange, 200,
                        tokenBody(
                                "access",
                                "property.rooms.read")));
        server.createContext(
                "/internal/properties/", exchange -> {
                    try {
                        respond(exchange, 200,
                                " ".repeat(1024 * 1024 + 1));
                    } catch (IOException ignored) {
                        // Client cancels oversized response.
                    }
                });
        var failure = assertThrows(
                ResponseStatusException.class,
                () -> lookup().getRoomIds(UUID.randomUUID()));
        assertEquals(503, failure.getStatusCode().value());
    }
    @Test
    void auth404IsNotMistakenForMissingProperty() {
        server.createContext("/oauth2/token", exchange ->
                respond(exchange, 404, "{}"));
        var failure = assertThrows(
                ResponseStatusException.class,
                () -> lookup().getRoomIds(UUID.randomUUID()));
        assertEquals(503, failure.getStatusCode().value());
    }
    @Test
    void rejectsUnexpectedClientIdentity() {
        assertThrows(
                IllegalStateException.class,
                () -> new WorkloadTokenClient(
                        http,
                        base + "/oauth2/token",
                        "billing-settlement-rental",
                        "test-secret"));
    }
}
