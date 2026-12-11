package com.rental.payment.config;

import static org.junit.jupiter.api.Assertions.*;

import com.rental.payment.integration.PaymentWorkloadTokenProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import org.springframework.security.oauth2.server.resource.introspection.OAuth2IntrospectionException;
import tools.jackson.databind.json.JsonMapper;

class PaymentWorkloadIntrospectionTest {
    private static final String KEY = "test-only-legacy-key-abcdefghijklmnopqrstuvwxyz";
    private static final String SECRET = "test:workload-secret";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private record Request(String authorization, String serviceKey, String body) {}

    @Test
    void selectsExactlyOneCredentialAndRenewsAfterAuthRejectsCachedBearer() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var grants = new ConcurrentLinkedQueue<Request>();
        var requests = new ConcurrentLinkedQueue<Request>();
        var grantStatus = new AtomicInteger(200);
        var introspectionStatus = new AtomicInteger(200);
        var owner = UUID.randomUUID().toString();
        server.createContext("/oauth2/token", exchange -> {
            grants.add(capture(exchange));
            respond(exchange, grantStatus.get(), JSON.writeValueAsString(Map.of("access_token", "token-" + grants.size(),
                    "token_type", "Bearer", "scope", "auth.tokens.introspect", "expires_in", 300)));
        });
        server.createContext("/internal/auth/introspect", exchange -> {
            var request = capture(exchange);
            requests.add(request);
            boolean active = !JSON.readTree(request.body()).path("token").asString().equals("revoked");
            respond(exchange, introspectionStatus.get(), active ? JSON.writeValueAsString(Map.of(
                    "active", true, "userId", owner, "role", "OWNER", "expiresAt", Instant.now().plusSeconds(300).toString()))
                    : "{\"active\":false}");
        });
        server.start();
        try {
            var base = "http://127.0.0.1:" + server.getAddress().getPort();
            var config = new SecurityConfig();
            var adapter = new PaymentWorkloadTokenProvider(base + "/oauth2/token", "", "", "", SECRET);
            var beans = new StaticListableBeanFactory(Map.of("workloadTokens", adapter));
            var credentials = beans.getBeanProvider(PaymentWorkloadTokenProvider.class);
            var legacy = config.tokenIntrospector(base, KEY, "LEGACY", credentials);
            assertEquals(owner, legacy.introspect("user-jwt").getName());
            assertEquals(new Request(null, KEY, "{\"token\":\"user-jwt\"}"), requests.poll());
            assertTrue(grants.isEmpty());

            var workload = config.tokenIntrospector(base, KEY, "TRANSITION", credentials);
            var principal = workload.introspect("user-jwt");
            assertEquals(owner, principal.getName());
            assertEquals(List.of("ROLE_OWNER"), principal.getAuthorities().stream().map(Object::toString).toList());
            assertThrows(BadOpaqueTokenException.class, () -> workload.introspect("revoked"));
            assertEquals(1, grants.size());
            var grant = grants.peek();
            assertEquals("Basic " + Base64.getEncoder().encodeToString(
                    "payment-introspection:test%3Aworkload-secret".getBytes(StandardCharsets.UTF_8)), grant.authorization());
            assertNull(grant.serviceKey());
            assertTrue(grant.body().contains("audience=auth-service"));
            assertTrue(grant.body().contains("scope=auth.tokens.introspect"));
            assertEquals(new Request("Bearer token-1", null, "{\"token\":\"user-jwt\"}"), requests.poll());
            assertEquals(new Request("Bearer token-1", null, "{\"token\":\"revoked\"}"), requests.poll());

            introspectionStatus.set(403);
            assertThrows(OAuth2IntrospectionException.class, () -> workload.introspect("user-jwt"));
            introspectionStatus.set(401);
            assertThrows(OAuth2IntrospectionException.class, () -> workload.introspect("user-jwt"));
            assertEquals(1, grants.size());
            assertEquals(new Request("Bearer token-1", null, "{\"token\":\"user-jwt\"}"), requests.poll());
            assertEquals(new Request("Bearer token-1", null, "{\"token\":\"user-jwt\"}"), requests.poll());
            assertTrue(requests.isEmpty());

            grantStatus.set(503);
            assertThrows(OAuth2IntrospectionException.class, () -> workload.introspect("user-jwt"));
            assertTrue(requests.isEmpty());
            grantStatus.set(200);
            introspectionStatus.set(200);
            assertEquals(owner, workload.introspect("user-jwt").getName());
            assertEquals(new Request("Bearer token-3", null, "{\"token\":\"user-jwt\"}"), requests.poll());
            assertThrows(IllegalArgumentException.class,
                    () -> config.tokenIntrospector(base, KEY, "WORKLOAD_ONLY", credentials));
        } finally {
            server.stop(0);
        }
    }

    private static Request capture(HttpExchange exchange) throws IOException {
        return new Request(exchange.getRequestHeaders().getFirst("Authorization"),
                exchange.getRequestHeaders().getFirst("X-Service-Key"),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
