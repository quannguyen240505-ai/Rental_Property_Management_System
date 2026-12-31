package com.rental.property.integration;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AuthCustomerNamesTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test void batchesTheRequestedIdsAndRejectsAnUnexpectedIdentity() throws IOException {
        UUID customer = UUID.randomUUID(), foreign = UUID.randomUUID();
        var idsRead = new AtomicReference<List<?>>();
        var bearer = new AtomicReference<String>();
        var returnForeign = new java.util.concurrent.atomic.AtomicBoolean();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth2/token", exchange -> respond(exchange, """
                {"access_token":"workload-fixture","token_type":"Bearer","scope":"auth.customer-names.read","expires_in":300}
                """));
        server.createContext("/internal/auth/customer-display-names", exchange -> {
            try (var request = exchange.getRequestBody()) {
                idsRead.set((List<?>) JSON.readValue(request.readAllBytes(), Map.class).get("ids"));
            }
            bearer.set(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, JSON.writeValueAsString(List.of(Map.of(
                    "id", returnForeign.get() ? foreign : customer, "fullName", "QA customer"))));
        });
        server.start();
        try {
            var client = new AuthCustomerNames("http://127.0.0.1:" + server.getAddress().getPort(), "fixture");
            assertEquals(Map.of(customer, "QA customer"), client.read(List.of(customer, customer)));
            assertEquals(List.of(customer.toString()), idsRead.get());
            assertEquals("Bearer workload-fixture", bearer.get());

            returnForeign.set(true);
            assertTrue(client.read(List.of(customer)).isEmpty());
        } finally {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, String payload) throws IOException {
        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
