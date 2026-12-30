package com.rental.billing.config;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class BillingOwnerLookupTest {
    @Test
    void usesScopedWorkloadAndFailsWithoutAnAuthoritativeRecipient() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        UUID owner = UUID.randomUUID();
        var credentials = new ArrayList<String>();
        var lookupRequests = new ArrayList<String>();
        var status = new AtomicInteger(200);
        var redirects = new AtomicInteger();
        server.createContext("/oauth2/token", exchange -> {
            credentials.add(exchange.getRequestMethod());
            credentials.add(exchange.getRequestHeaders().getFirst("Authorization"));
            credentials.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"access_token\":\"token\",\"token_type\":\"Bearer\"}");
        });
        server.createContext("/internal/auth/owner", exchange -> {
            lookupRequests.add(exchange.getRequestMethod());
            lookupRequests.add(exchange.getRequestHeaders().getFirst("Authorization"));
            lookupRequests.add(exchange.getRequestHeaders().getFirst("X-Service-Key"));
            exchange.getResponseHeaders().set("Location", "/redirect");
            String body = status.get() == 200 ? "{\"ownerUserId\":\"" + owner + "\"}" : "{}";
            respond(exchange, status.get(), body);
        });
        server.createContext("/redirect", exchange -> {
            redirects.incrementAndGet();
            respond(exchange, 200, "{}");
        });
        server.start();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        var client = new BillingOwnerLookup(baseUrl, "test:secret");
        try {
            assertEquals(new BillingOwnerLookup.Result(BillingOwnerLookup.Status.FOUND, owner), client.lookup());
            assertEquals(List.of("POST", "Basic " + Base64.getEncoder().encodeToString(
                    "billing-owner-lookup:test%3Asecret".getBytes(StandardCharsets.UTF_8)),
                    "grant_type=client_credentials&audience=auth-service&scope=auth.owner.read"), credentials);
            assertEquals("GET", lookupRequests.get(0));
            assertEquals("Bearer token", lookupRequests.get(1));
            assertNull(lookupRequests.get(2));
            status.set(404);
            assertEquals(new BillingOwnerLookup.Result(BillingOwnerLookup.Status.NOT_FOUND, null), client.lookup());
            status.set(409);
            assertEquals(new BillingOwnerLookup.Result(BillingOwnerLookup.Status.CONFLICT, null), client.lookup());
            status.set(503);
            assertEquals(new BillingOwnerLookup.Result(BillingOwnerLookup.Status.UNAVAILABLE, null), client.lookup());
            status.set(302);
            assertEquals(new BillingOwnerLookup.Result(BillingOwnerLookup.Status.UNAVAILABLE, null), client.lookup());
            assertEquals(0, redirects.get());
            assertEquals(new BillingOwnerLookup.Result(BillingOwnerLookup.Status.UNAVAILABLE, null),
                    new BillingOwnerLookup(baseUrl, "").lookup());
        } finally {
            server.stop(0);
        }
        assertEquals(new BillingOwnerLookup.Result(BillingOwnerLookup.Status.UNAVAILABLE, null), client.lookup());
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
