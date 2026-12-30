package com.rental.property.integration;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RoomHoldDepositClientTest {
    private final UUID hold = UUID.randomUUID();
    private final UUID receipt = UUID.randomUUID();
    private final String valid = """
            {"receiptId":"%s","receiptReference":"DC-test","holdId":"%s","propertyId":"%s",
             "roomId":"%s","customerId":"%s","amount":1,"status":"OWNER_VERIFIED","eligible":true,"reasonCode":"ELIGIBLE"}
            """.formatted(receipt, hold, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    private final AtomicReference<String> grant = new AtomicReference<>();
    private final AtomicReference<String> authHeader = new AtomicReference<>();
    private final CountDownLatch resumePayment = new CountDownLatch(1);
    private volatile String body = valid;
    private volatile int status = 200;
    private volatile boolean stalled;
    private HttpServer server;
    private RoomHoldDepositClient client;

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth2/token", exchange -> {
            grant.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(exchange, 200, """
                    {"access_token":"workload-test-token","token_type":"Bearer","expires_in":300,
                     "scope":"payment.room-hold-deposits.read"}
                    """);
        });
        server.createContext("/internal/room-holds/" + hold + "/deposit-approval", exchange -> {
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            try {
                if (stalled) resumePayment.await(10, TimeUnit.SECONDS);
                reply(exchange, status, body);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                exchange.close();
            }
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = new RoomHoldDepositClient(base, base, "test-only");
    }

    @AfterEach void stop() {
        resumePayment.countDown();
        server.stop(0);
    }

    @Test void sendsOnlyWorkloadCredentialAndReadsEvidenceForHold() {
        var result = client.read(hold).orElseThrow();
        assertEquals(receipt, result.receiptId());
        assertEquals(hold, result.holdId());
        assertEquals("DC-test", result.receiptReference());
        assertTrue(result.eligible());
        assertEquals("Bearer workload-test-token", authHeader.get());
        assertEquals("grant_type=client_credentials&scope=payment.room-hold-deposits.read&audience=payment-service",
                grant.get());
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 401, 403, 404, 500, 503})
    void failsClosedOnUnexpectedUpstreamStatus(int responseStatus) {
        status = responseStatus;
        assertStatus(503);
    }

    @Test void mapsOnlyKnownMissingReceiptResponseToEmpty() {
        status = 404;
        body = "{\"code\":\"HOLD_DEPOSIT_NOT_FOUND\"}";
        assertTrue(client.read(hold).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "malformed", "\"true\"", "true{}", "false", "0"})
    void failsClosedOnMalformedOrInconsistentEvidence(String value) {
        body = switch (value) {
            case "false" -> valid.replace("OWNER_VERIFIED", "CANCELLED");
            case "0" -> valid.replace("\"amount\":1", "\"amount\":0");
            case "\"true\"", "true{}" -> valid.replace("\"eligible\":true", "\"eligible\":" + value);
            default -> value;
        };
        assertStatus(503);
    }

    @Test void rejectsMissingUnknownOrInconsistentReason() {
        body = valid.replace(",\"reasonCode\":\"ELIGIBLE\"", "");
        assertStatus(503);
        body = valid.replace("ELIGIBLE", "FUTURE_REASON");
        assertStatus(503);
        body = valid.replace("ELIGIBLE", "CASH_HANDOVER_REQUIRED");
        assertStatus(503);
    }

    @Test void timesOutWhenPaymentDoesNotRespond() {
        stalled = true;
        assertStatus(503);
    }

    private void assertStatus(int expected) {
        assertEquals(expected, assertThrows(ResponseStatusException.class, () -> client.read(hold))
                .getStatusCode().value());
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
