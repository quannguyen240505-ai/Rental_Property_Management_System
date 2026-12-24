package com.rental.billing;

import com.rental.billing.service.RentalSettlementClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class RentalSettlementClientTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final UUID CONTRACT = UUID.randomUUID(), CHECKOUT = UUID.randomUUID(), SETTLEMENT = UUID.randomUUID(),
            ROOM = UUID.randomUUID(), PROPERTY = UUID.randomUUID(), TENANT = UUID.randomUUID(), RECEIPT = UUID.randomUUID(),
            OP = UUID.randomUUID(), ACK = UUID.randomUUID();
    private static final String PREFIX = "/internal/contracts/" + CONTRACT;

    @Test
    void sevenEndpointsUseExactMethodScopeAndWireContract() throws Exception {
        var tokenScope = new AtomicReference<String>();
        var observed = new AtomicReference<String>();
        var payload = new AtomicReference<String>();
        var result = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth2/token", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            tokenScope.set(body.substring(body.indexOf("&scope=") + 7));
            if (!body.startsWith("grant_type=client_credentials&audience=rental-service&scope=")
                    || !"Basic YmlsbGluZy1zZXR0bGVtZW50LXJlbnRhbDp0ZXN0".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                reply(ex, 401, "{}"); return;
            }
            reply(ex, 200, "{\"access_token\":\"test-token\",\"token_type\":\"Bearer\",\"expires_in\":300,\"scope\":\"" + tokenScope.get() + "\"}");
        });
        server.createContext(PREFIX, ex -> {
            observed.set(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
            payload.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (!"Bearer test-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) { reply(ex, 401, "{}"); return; }
            reply(ex, 200, result.get());
        });
        server.start();
        try {
            var client = client(server, true);
            result.set(JSON.writeValueAsString(new RentalSettlementClient.CheckoutContext(CHECKOUT, CONTRACT, ROOM,
                    PROPERTY, TENANT, "2026-12-14", true, "ACTIVE", "2026-12-14T12:00:00")));
            assertEquals(CHECKOUT, client.checkout(CONTRACT).checkoutId());
            check(observed, tokenScope, "GET", "/checkout-context", "rental.settlement.read");
            result.set(JSON.writeValueAsString(new RentalSettlementClient.DepositBalance(CONTRACT, 1L, "VND", 100L,
                    0L, 0L, 0L, 100L, List.of(new RentalSettlementClient.ReceiptBalance(RECEIPT, 100L, 100L)))));
            assertEquals(100L, client.balance(CONTRACT).availableAmount().longValue());
            check(observed, tokenScope, "GET", "/deposit-balance", "rental.settlement.read");
            String hold = "/deposit-holds/" + SETTLEMENT;
            result.set(ack("HELD", 100L));
            assertEquals(ACK, client.hold(CONTRACT, SETTLEMENT, new RentalSettlementClient.HoldRequest(OP, CHECKOUT, 1,
                    100, List.of(new RentalSettlementClient.ReceiptAllocation(RECEIPT, 100)))).ackId());
            check(observed, tokenScope, "PUT", hold, "rental.settlement.allocate");
            assertEquals(RECEIPT.toString(), JSON.readTree(payload.get()).path("receipts").get(0).path("sourceReceiptId").asString());
            result.set(ack("APPLIED", 100L));
            client.apply(CONTRACT, SETTLEMENT, new RentalSettlementClient.ApplyRequest(OP, CHECKOUT, 2, 60, 10, 30,
                    List.of("ledger"), List.of("refund")));
            check(observed, tokenScope, "POST", hold + "/apply", "rental.settlement.allocate");
            var apply = JSON.readTree(payload.get());
            assertEquals(8, apply.size());
            assertEquals(30L, apply.path("refundPaidAmount").asLong());
            assertEquals("refund", apply.path("paymentEvidenceReferences").get(0).asString());
            result.set(ack("RELEASED", 100L));
            client.release(CONTRACT, SETTLEMENT, new RentalSettlementClient.ReleaseRequest(OP, CHECKOUT, 2));
            check(observed, tokenScope, "POST", hold + "/release", "rental.settlement.allocate");
            result.set(ack("COMPLETED", null));
            client.complete(CONTRACT, new RentalSettlementClient.CompletionRequest(OP, CHECKOUT, SETTLEMENT));
            check(observed, tokenScope, "POST", "/finance-completion", "rental.settlement.complete");
            assertEquals(3, JSON.readTree(payload.get()).size());
            assertEquals(ACK, client.operation(CONTRACT, SETTLEMENT, OP).ackId());
            check(observed, tokenScope, "GET", "/finance-operations/" + OP, "rental.settlement.read");
            // A mismatched ACK must never be accepted as success.
            result.set(JSON.writeValueAsString(new RentalSettlementClient.Ack(ACK, UUID.randomUUID(), SETTLEMENT,
                    CONTRACT, "COMPLETED", null, "2026-12-14T12:00:00Z")));
            assertEquals(502, assertThrows(ResponseStatusException.class,
                    () -> client.operation(CONTRACT, SETTLEMENT, OP)).getStatusCode().value());
        } finally { server.stop(0); }
    }

    @Test
    void disabledClientAndUncertainWriteFailClosedWithoutRetry() throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth2/token", ex -> reply(ex, 200,
                "{\"access_token\":\"test-token\",\"token_type\":\"Bearer\",\"expires_in\":300,\"scope\":\"rental.settlement.complete\"}"));
        server.createContext(PREFIX, ex -> { calls.incrementAndGet(); reply(ex, 503, "{}"); });
        server.start();
        try {
            var request = new RentalSettlementClient.CompletionRequest(OP, CHECKOUT, SETTLEMENT);
            assertEquals(503, assertThrows(ResponseStatusException.class,
                    () -> client(server, false).complete(CONTRACT, request)).getStatusCode().value());
            assertEquals(0, calls.get());
            assertEquals(503, assertThrows(ResponseStatusException.class,
                    () -> client(server, true).complete(CONTRACT, request)).getStatusCode().value());
            assertEquals(1, calls.get());
        } finally { server.stop(0); }
    }
    private static RentalSettlementClient client(HttpServer server, boolean enabled) {
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        return new RentalSettlementClient(url, url, "test", enabled);
    }
    private static String ack(String status, Long amount) {
        return JSON.writeValueAsString(new RentalSettlementClient.Ack(ACK, OP, SETTLEMENT, CONTRACT, status,
                amount, "2026-12-14T12:00:00Z"));
    }
    private static void check(AtomicReference<String> observed, AtomicReference<String> scope,
            String method, String suffix, String expectedScope) {
        assertEquals(method + " " + PREFIX + suffix, observed.get());
        assertEquals(expectedScope, scope.get());
    }
    private static void reply(HttpExchange ex, int code, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, body.length);
        try (var out = ex.getResponseBody()) { out.write(body); }
    }
}
