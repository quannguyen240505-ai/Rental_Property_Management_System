package com.rental.rental.integration;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import com.rental.rental.property.HttpPropertyLifecycleClient;
import com.rental.rental.property.PropertyOccupyRequest;
import com.rental.rental.property.PropertyReleaseRequest;
import com.rental.rental.property.PropertyLifecycleAck;
import com.rental.rental.dto.BillingSettlementVerificationResponse;
import com.rental.rental.dto.PaymentSettlementVerificationResponse;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpExchange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
class RentalWorkloadHttpClientTest {
    private HttpServer server;
    private ExecutorService executor;
    private String baseUrl;
    private RentalWorkloadHttpClient http;
    private RentalWorkloadTokenClient tokens;
    private final JsonMapper json =
            JsonMapper.builder().build();
    private final AtomicInteger tokenCalls =
            new AtomicInteger();
    private final AtomicInteger resourceCalls =
            new AtomicInteger();
    private final AtomicInteger resourceStatus =
            new AtomicInteger(200);
    private final AtomicInteger rejectedRequests =
            new AtomicInteger();
    private final AtomicReference<String> tokenForm =
            new AtomicReference<>();
    private final AtomicReference<String> basicHeader =
            new AtomicReference<>();
    private final List<String> resourceTokens =
            new CopyOnWriteArrayList<>();
    private final List<String> requestBodies =
            new CopyOnWriteArrayList<>();
    private final UUID roomId = UUID.randomUUID();
    private final UUID contractId = UUID.randomUUID();
    private final UUID propertyId = UUID.randomUUID();
    private final UUID occupancyId = UUID.randomUUID();
    private final UUID settlementId = UUID.randomUUID();
    private final UUID checkoutId = UUID.randomUUID();
    private final UUID tenantUserId = UUID.randomUUID();
    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0),
                0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext(
                "/oauth2/token",
                this::issueToken);
        server.createContext(
                "/resource",
                this::resource);
        server.createContext(
                "/redirect",
                exchange -> {
                    exchange.getResponseHeaders()
                            .set("Location", "/resource");
                    reply(exchange, 302, "{}");
                });
        server.createContext(
                "/oversized",
                exchange -> reply(
                        exchange,
                        200,
                        "x".repeat(1024 * 1024 + 1)));
        server.createContext(
                "/slow-body",
                exchange -> {
                    try {
                        exchange.sendResponseHeaders(200, 0);
                        exchange.getResponseBody()
                                .write('{');
                        exchange.getResponseBody().flush();
                        Thread.sleep(12000);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } finally {
                        exchange.close();
                    }
                });
        server.createContext(
                "/internal/rooms/",
                this::propertyLifecycle);
        server.createContext(
                "/internal/settlements/",
                this::financeVerification);
        server.start();
        baseUrl = "http://127.0.0.1:"
                + server.getAddress().getPort();
        http = new RentalWorkloadHttpClient(json);
        tokens = new RentalWorkloadTokenClient(
                http,
                baseUrl);
    }
    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }
    @Test
    void tokenUsesBasicAuthenticationAndOAuthForm() {
        String value = tokens.token(
                "rental-test",
                "test-secret",
                "billing-service",
                "billing.settlements.read");
        assertEquals("token-1", value);
        assertEquals(
                "Basic " + Base64.getEncoder()
                        .encodeToString(
                                "rental-test:test-secret".getBytes(
                                        StandardCharsets.UTF_8)),
                basicHeader.get());
        assertTrue(tokenForm.get().contains(
                "grant_type=client_credentials"));
        assertTrue(tokenForm.get().contains(
                "audience=billing-service"));
        assertTrue(tokenForm.get().contains(
                "scope=billing.settlements.read"));
        assertFalse(tokenForm.get().contains(
                "test-secret"));
        assertEquals(1, tokenCalls.get());
    }
    @Test
    void tokenCacheIsolatedByClientAudienceAndScope() {
        String first = tokens.token(
                "client-a",
                "test-secret",
                "billing-service",
                "billing.settlements.read");
        String replay = tokens.token(
                "client-a",
                "test-secret",
                "billing-service",
                "billing.settlements.read");
        assertEquals(first, replay);
        String differentAudience = tokens.token(
                "client-a",
                "test-secret",
                "payment-service",
                "billing.settlements.read");
        String differentClient = tokens.token(
                "client-b",
                "test-secret",
                "billing-service",
                "billing.settlements.read");
        String differentScope = tokens.token(
                "client-a",
                "test-secret",
                "billing-service",
                "billing.other.read");
        assertNotEquals(first, differentAudience);
        assertNotEquals(first, differentClient);
        assertNotEquals(first, differentScope);
        assertEquals(4, tokenCalls.get());
    }
    @Test
    void unauthorizedRefreshesTokenAndRetriesOnce() {
        rejectedRequests.set(1);
        Map<?, ?> response = callResource();
        assertEquals(Boolean.TRUE, response.get("ok"));
        assertEquals(2, tokenCalls.get());
        assertEquals(2, resourceCalls.get());
        assertEquals(
                List.of(
                        "Bearer token-1",
                        "Bearer token-2"),
                resourceTokens);
    }
    @Test
    void repeatedUnauthorizedStopsAfterOneRetry() {
        resourceStatus.set(401);
        assertThrows(
                FinanceEvidenceUnavailableException.class,
                this::callResource);
        assertEquals(2, tokenCalls.get());
        assertEquals(2, resourceCalls.get());
    }
    @Test
    void forbiddenAndServerErrorsDoNotRefreshToken() {
        for (int status : List.of(403, 409, 503)) {
            resourceStatus.set(status);
            assertThrows(
                    FinanceEvidenceUnavailableException.class,
                    this::callResource);
        }
        assertEquals(1, tokenCalls.get());
        assertEquals(3, resourceCalls.get());
    }
    @Test
    void redirectsAreNotFollowed() {
        assertThrows(
                FinanceEvidenceUnavailableException.class,
                () -> http.get(
                        URI.create(baseUrl + "/redirect"),
                        "test-token",
                        Map.class));
        assertEquals(0, resourceCalls.get());
    }
    @Test
    void rejectsOversizedResponse() {
        assertThrows(
                FinanceEvidenceUnavailableException.class,
                () -> http.get(
                        URI.create(baseUrl + "/oversized"),
                        "test-token",
                        Map.class));
    }
    @Test
    void responseBodyTimeoutIsBounded() {
        Instant started = Instant.now();
        assertThrows(
                FinanceEvidenceUnavailableException.class,
                () -> http.get(
                        URI.create(baseUrl + "/slow-body"),
                        "test-token",
                        Map.class));
        assertTrue(
                Duration.between(
                        started,
                        Instant.now()).toMillis() < 10000,
                "Slow response body must not block indefinitely");
    }
    @Test
    void propertyRetryPreservesPayloadAndOccupancyIdentity() {
        var client = new HttpPropertyLifecycleClient(
                http,
                tokens,
                baseUrl,
                "test-property-secret");
        var request = new PropertyOccupyRequest(
                UUID.randomUUID(),
                contractId,
                propertyId,
                occupancyId,
                tenantUserId,
                null);
        rejectedRequests.set(1);
        var occupied = client.occupy(
                roomId,
                request);
        assertEquals(
                request.operationId(),
                occupied.operationId());
        assertEquals(
                occupancyId,
                occupied.occupancyId());
        assertEquals(
                "OCCUPIED",
                occupied.roomStatus());
        assertEquals(2, requestBodies.size());
        assertEquals(
                requestBodies.get(0),
                requestBodies.get(1));
        var release = new PropertyReleaseRequest(
                UUID.randomUUID(),
                contractId,
                propertyId,
                occupancyId);
        var available = client.release(
                roomId,
                release);
        assertEquals(
                release.operationId(),
                available.operationId());
        assertEquals(
                occupancyId,
                available.occupancyId());
        assertEquals(
                "AVAILABLE",
                available.roomStatus());
        assertEquals(2, tokenCalls.get());
        assertEquals(3, requestBodies.size());
    }
    @Test
    void financeGatewayUsesSeparateWorkloadTokens() {
        var gateway = new HttpFinanceVerificationGateway(
                http,
                tokens,
                baseUrl,
                baseUrl,
                "test-billing-secret",
                "test-payment-secret");
        var billing = gateway.billing(settlementId);
        var payment = gateway.payment(settlementId);
        assertEquals(
                settlementId,
                billing.settlementId());
        assertEquals(
                settlementId,
                payment.settlementId());
        assertEquals(
                200000L,
                billing.debtOffsetAmount());
        assertEquals(
                200000L,
                payment.refundPaidAmount());
        assertEquals(2, tokenCalls.get());
        assertEquals(
                List.of(
                        "Bearer token-1",
                        "Bearer token-2"),
                resourceTokens);
        gateway.billing(settlementId);
        gateway.payment(settlementId);
        assertEquals(2, tokenCalls.get());
    }
    private Map<?, ?> callResource() {
        return tokens.withToken(
                "rental-test",
                "test-secret",
                "billing-service",
                "billing.settlements.read",
                token -> http.get(
                        URI.create(baseUrl + "/resource"),
                        token,
                        Map.class));
    }
    private void issueToken(HttpExchange exchange)
            throws IOException {
        int sequence = tokenCalls.incrementAndGet();
        basicHeader.set(
                exchange.getRequestHeaders()
                        .getFirst("Authorization"));
        String form = new String(
                exchange.getRequestBody().readAllBytes(),
                StandardCharsets.UTF_8);
        tokenForm.set(form);
        String scope = "";
        for (String part : form.split("&")) {
            if (part.startsWith("scope=")) {
                scope = URLDecoder.decode(
                        part.substring(6),
                        StandardCharsets.UTF_8);
            }
        }
        reply(
                exchange,
                200,
                json.writeValueAsString(
                        Map.of(
                                "access_token",
                                "token-" + sequence,
                                "token_type",
                                "Bearer",
                                "expires_in",
                                300,
                                "scope",
                                scope)));
    }
    private void resource(HttpExchange exchange)
            throws IOException {
        resourceCalls.incrementAndGet();
        resourceTokens.add(
                exchange.getRequestHeaders()
                        .getFirst("Authorization"));
        if (rejectNext()) {
            reply(exchange, 401, "{}");
            return;
        }
        reply(
                exchange,
                resourceStatus.get(),
                "{\"ok\":true}");
    }
    private boolean rejectNext() {
        return rejectedRequests.getAndUpdate(
                value -> Math.max(0, value - 1)) > 0;
    }
    private void propertyLifecycle(HttpExchange exchange)
            throws IOException {
        String body = new String(
                exchange.getRequestBody().readAllBytes(),
                StandardCharsets.UTF_8);
        requestBodies.add(body);
        if (rejectNext()) {
            reply(exchange, 401, "{}");
            return;
        }
        var payload = json.readTree(body);
        boolean occupy = exchange.getRequestURI()
                .getPath().endsWith("/occupy");
        var ack = new PropertyLifecycleAck(
                UUID.fromString(
                        payload.get("operationId").asString()),
                contractId,
                propertyId,
                roomId,
                occupancyId,
                occupy ? "OCCUPIED" : "AVAILABLE",
                Instant.now());
        reply(
                exchange,
                200,
                json.writeValueAsString(ack));
    }
    private void financeVerification(HttpExchange exchange)
            throws IOException {
        resourceTokens.add(
                exchange.getRequestHeaders()
                        .getFirst("Authorization"));
        boolean payment = exchange.getRequestURI()
                .getPath()
                .endsWith("/payment-verification");
        Object response;
        if (payment) {
            response =
                    new PaymentSettlementVerificationResponse(
                            settlementId,
                            checkoutId,
                            contractId,
                            200000L,
                            0L,
                            "TEST_CONFIRMED",
                            "TEST_NOT_REQUIRED",
                            List.of("refund-1"),
                            List.of(),
                            Instant.now());
        } else {
            response =
                    new BillingSettlementVerificationResponse(
                            settlementId,
                            checkoutId,
                            contractId,
                            "PROCESSING",
                            200000L,
                            100000L,
                            200000L,
                            0L,
                            0L,
                            List.of("ledger-1"),
                            null,
                            false,
                            null);
        }
        reply(
                exchange,
                200,
                json.writeValueAsString(response));
    }
    private void reply(
            HttpExchange exchange,
            int status,
            String body) throws IOException {
        byte[] bytes =
                body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(
                "Content-Type",
                "application/json");
        exchange.sendResponseHeaders(
                status,
                bytes.length);
        try (var output =
                     exchange.getResponseBody()) {
            output.write(bytes);
        } finally {
            exchange.close();
        }
    }
}
