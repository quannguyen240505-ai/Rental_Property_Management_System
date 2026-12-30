package com.rental.rental.property;
import com.sun.net.httpserver.HttpExchange;
import com.rental.rental.integration.RentalWorkloadHttpClient;
import tools.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class WorkloadHttpIntegrationTest {
    private HttpServer server;
    private String baseUrl;
    @BeforeEach
    void setup() throws IOException {
        server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:"
                + server.getAddress().getPort();
    }
    @AfterEach
    void cleanup() {
        if (server != null) {
            server.stop(0);
        }
    }
    private void respond(
            HttpExchange exchange, int status, String json)
            throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(
                "Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
    private RentalWorkloadHttpClient transport() {
        return new RentalWorkloadHttpClient(
                JsonMapper.builder().build());
    }
    private WorkloadTokenClient tokenClient() {
        return new WorkloadTokenClient(
                transport(),
                baseUrl + "/oauth2/token",
                "rental-property-lookup",
                "test-secret");
    }
    private WorkloadTokenClient mockToken() {
        WorkloadTokenClient token =
                mock(WorkloadTokenClient.class);
        when(token.withAccessToken(any()))
                .thenAnswer(invocation -> {
                    java.util.function.Function<String, Object>
                            action = invocation.getArgument(0);
                    return action.apply("test-token");
                });
        return token;
    }
    @Test
    void tokenClientUsesBasicAuthAndFormGrant() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/oauth2/token", exchange -> {
            calls.incrementAndGet();
            String authorization = exchange.getRequestHeaders()
                    .getFirst("Authorization");
            String body = new String(
                    exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8);
            assertTrue(authorization.startsWith("Basic "));
            assertTrue(body.contains("grant_type=client_credentials"));
            assertTrue(body.contains("scope=property.rooms.read"));
            assertTrue(body.contains("audience=property-service"));
            respond(exchange, 200, """
                    {
                      "access_token":"access-1",
                      "token_type":"Bearer",
                      "expires_in":300,"scope":"property.rooms.read"
                    }
                    """);
        });
        assertEquals("access-1", tokenClient().getAccessToken());
        assertEquals(1, calls.get());
    }
    @Test
    void tokenClientCachesValidToken() {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/oauth2/token", exchange -> {
            calls.incrementAndGet();
            respond(exchange, 200, """
                    {
                      "access_token":"cached-token",
                      "token_type":"Bearer",
                      "expires_in":300,"scope":"property.rooms.read"
                    }
                    """);
        });
        WorkloadTokenClient client = tokenClient();
        assertEquals("cached-token", client.getAccessToken());
        assertEquals("cached-token", client.getAccessToken());
        assertEquals(1, calls.get());
    }
    @Test
    void tokenClientRejectsInvalidResponse() {
        server.createContext("/oauth2/token", exchange ->
                respond(exchange, 200, """
                        {
                          "access_token":"",
                          "token_type":"Bearer",
                          "expires_in":300,"scope":"property.rooms.read"
                        }
                        """));
        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> tokenClient().getAccessToken());
        assertEquals(503, exception.getStatusCode().value());
    }
    @Test
    void tokenClientFailsClosedOnServerError() {
        server.createContext("/oauth2/token", exchange ->
                respond(exchange, 500, "{\"error\":\"server_error\"}"));
        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> tokenClient().getAccessToken());
        assertEquals(503, exception.getStatusCode().value());
    }
    @Test
    void propertyLookupReturnsDistinctRoomIds() {
        UUID propertyId = UUID.randomUUID();
        UUID roomId = UUID.randomUUID();
        server.createContext("/internal/properties/", exchange -> {
            assertEquals(
                    "Bearer test-token",
                    exchange.getRequestHeaders()
                            .getFirst("Authorization"));
            assertEquals(
                    "/internal/properties/" + propertyId + "/room-ids",
                    exchange.getRequestURI().getPath());
            respond(exchange, 200,
                    "[\"" + roomId + "\",\"" + roomId + "\"]");
        });
        var lookup = new HttpInternalPropertyRoomLookup(
                transport(), baseUrl, mockToken());
        assertEquals(
                List.of(roomId), lookup.getRoomIds(propertyId));
    }
    @Test
    void propertyLookupAllowsExistingPropertyWithNoRooms() {
        server.createContext("/internal/properties/", exchange ->
                respond(exchange, 200, "[]"));
        var lookup = new HttpInternalPropertyRoomLookup(
                transport(), baseUrl, mockToken());
        assertEquals(List.of(),
                lookup.getRoomIds(UUID.randomUUID()));
    }
    @Test
    void propertyLookupMaps404Correctly() {
        server.createContext("/internal/properties/", exchange ->
                respond(exchange, 404, "{\"error\":\"not_found\"}"));
        var lookup = new HttpInternalPropertyRoomLookup(
                transport(), baseUrl, mockToken());
        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> lookup.getRoomIds(UUID.randomUUID()));
        assertEquals(404, exception.getStatusCode().value());
    }
    @Test
    void propertyLookupRejectsUnauthorizedResponse() {
        server.createContext("/internal/properties/", exchange ->
                respond(exchange, 401, "{\"error\":\"unauthorized\"}"));
        var lookup = new HttpInternalPropertyRoomLookup(
                transport(), baseUrl, mockToken());
        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> lookup.getRoomIds(UUID.randomUUID()));
        assertEquals(503, exception.getStatusCode().value());
    }
    @Test
    void propertyLookupRejectsForbiddenResponse() {
        server.createContext("/internal/properties/", exchange ->
                respond(exchange, 403, "{\"error\":\"forbidden\"}"));
        var lookup = new HttpInternalPropertyRoomLookup(
                transport(), baseUrl, mockToken());
        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> lookup.getRoomIds(UUID.randomUUID()));
        assertEquals(503, exception.getStatusCode().value());
    }
    @Test
    void propertyLookupFailsClosedOnServerError() {
        server.createContext("/internal/properties/", exchange ->
                respond(exchange, 500, "{\"error\":\"server_error\"}"));
        var lookup = new HttpInternalPropertyRoomLookup(
                transport(), baseUrl, mockToken());
        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> lookup.getRoomIds(UUID.randomUUID()));
        assertEquals(503, exception.getStatusCode().value());
    }
    @Test
    void propertyLookupRejectsMalformedResponse() {
        server.createContext("/internal/properties/", exchange ->
                respond(exchange, 200, "{\"roomIds\":[]}"));
        var lookup = new HttpInternalPropertyRoomLookup(
                transport(), baseUrl, mockToken());
        ResponseStatusException exception = assertThrows(
                ResponseStatusException.class,
                () -> lookup.getRoomIds(UUID.randomUUID()));
        assertEquals(503, exception.getStatusCode().value());
    }
}
