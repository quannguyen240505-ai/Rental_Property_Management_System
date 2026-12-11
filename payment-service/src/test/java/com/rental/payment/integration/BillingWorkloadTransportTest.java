package com.rental.payment.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.rental.payment.integration.PaymentWorkloadTokenProvider.Client;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class BillingWorkloadTransportTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private HttpServer auth;
    private HttpServer billing;
    private final AtomicInteger authCalls = new AtomicInteger();
    private final AtomicInteger reserveCalls = new AtomicInteger();
    private final AtomicInteger applyCalls = new AtomicInteger();
    private final AtomicInteger ackCalls = new AtomicInteger();
    private final AtomicInteger redirectCalls = new AtomicInteger();
    private final Map<String, String> methodBody = new ConcurrentHashMap<>();
    private final Map<String, String> methodToken = new ConcurrentHashMap<>();
    private volatile int billingStatus = 200;
    private volatile long billingDelayMillis;
    private volatile String ackBody;
    private PaymentWorkloadTokenProvider tokens;
    private BillingWorkloadTransport transport;
    private UUID invoice;
    private UUID tenant;
    private UUID transaction;
    private UUID reservation;

    @BeforeEach
    void startFixtures() throws Exception {
        auth = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        auth.createContext("/oauth2/token", exchange -> {
            authCalls.incrementAndGet();
            String[] basic = new String(Base64.getDecoder().decode(
                    exchange.getRequestHeaders().getFirst("Authorization").substring("Basic ".length())),
                    StandardCharsets.UTF_8).split(":", 2);
            String client = basic[0];
            String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String scope = java.net.URLDecoder.decode(form.substring(form.indexOf("scope=") + 6,
                    form.indexOf("&audience=")), StandardCharsets.UTF_8);
            respond(exchange, 200, "{\"access_token\":\"token-" + client + "-" + authCalls.get()
                    + "\",\"token_type\":\"Bearer\",\"expires_in\":300,\"scope\":\""
                    + scope + "\"}");
        });
        auth.start();

        billing = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        billing.createContext("/redirect-target", exchange -> {
            redirectCalls.incrementAndGet();
            respond(exchange, 200, "{}");
        });
        billing.createContext("/internal/", exchange -> {
            String key = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            methodBody.put(key, body);
            methodToken.put(key, exchange.getRequestHeaders().getFirst("Authorization"));
            if (billingDelayMillis > 0) {
                try { Thread.sleep(billingDelayMillis); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            }
            if (key.contains("/prepare")) respond(exchange, billingStatus, reservationResponse("CHECKOUT_STARTED"));
            else if (key.contains("/release")) respond(exchange, billingStatus, reservationResponse("RELEASED"));
            else if (key.startsWith("PUT ")) {
                int call = reserveCalls.incrementAndGet();
                int status = billingStatus == 401 && call > 1 ? 200
                        : (call == 1 && billingStatus == 401 ? 401 : billingStatus);
                if (status == 302) exchange.getResponseHeaders().set("Location", "/redirect-target");
                respond(exchange, status, reservationResponse("RESERVED"));
            } else if (key.startsWith("GET ") && key.contains("/payment-reservations/")) {
                respond(exchange, billingStatus, reservationResponse("RESERVED"));
            } else if (key.equals("POST /internal/online-payment-applications")) {
                applyCalls.incrementAndGet();
                if (billingStatus == 0) { exchange.close(); return; }
                respond(exchange, billingStatus, ackBody);
            } else if (key.startsWith("GET /internal/online-payment-applications/")) {
                ackCalls.incrementAndGet();
                respond(exchange, billingStatus == 0 ? 200 : billingStatus, ackBody);
            } else respond(exchange, 404, "{}");
        });
        billing.start();

        tokens = new PaymentWorkloadTokenProvider("http://127.0.0.1:" + auth.getAddress().getPort() + "/oauth2/token",
                Map.of(Client.CHECKOUT, "checkout-secret", Client.RECONCILIATION, "reconciliation-secret",
                        Client.OUTBOX, "outbox-secret"), HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
                Clock.systemUTC());
        transport = new BillingWorkloadTransport("http://127.0.0.1:" + billing.getAddress().getPort(), tokens,
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build());
        invoice = UUID.randomUUID(); tenant = UUID.randomUUID(); transaction = UUID.randomUUID(); reservation = UUID.randomUUID();
    }

    @AfterEach
    void stopFixtures() {
        if (billing != null) billing.stop(0);
        if (auth != null) auth.stop(0);
    }

    @Test
    void routesOperationsThroughTheWorkloadClientForEachScope() {
        var request = new BillingReservationClient.Request(invoice, transaction, tenant, 7000, "VND");
        assertThat(transport.reserve(request).status()).isEqualTo(BillingReservationClient.Status.RESERVED);
        transport.find(transaction);
        transport.findForReconciliation(transaction);
        transport.prepareCheckout(transaction, reservation);
        transport.releaseAfterVerifiedClosure(transaction, new BillingReservationClient.Release(reservation,
                transaction, BillingReservationClient.TerminalStatus.CANCELLED, 0, "PAYOS:123:abcd:CANCELLED"));

        assertThat(methodToken.get("PUT /internal/payment-reservations/" + transaction))
                .startsWith("Bearer token-payment-checkout-");
        assertThat(methodToken.get("GET /internal/payment-reservations/" + transaction))
                .startsWith("Bearer token-payment-reconciliation-");
        assertThat(methodToken.get("POST /internal/payment-reservations/" + transaction + "/prepare"))
                .startsWith("Bearer token-payment-checkout-");
        String release = methodBody.get("POST /internal/payment-reservations/" + transaction + "/release");
        assertThat(release).contains("\"amountReceived\":0", "\"evidenceReference\":\"PAYOS:123:abcd:CANCELLED\"");
        assertThat(methodToken.get("POST /internal/payment-reservations/" + transaction + "/release"))
                .startsWith("Bearer token-payment-reconciliation-");
    }

    @Test
    void retries401OnceWithSameReservationPayloadAndOnlyRejectedTokenInvalidated() {
        billingStatus = 401;
        var request = new BillingReservationClient.Request(invoice, transaction, tenant, 7000, "VND");
        assertThat(transport.reserve(request).status()).isEqualTo(BillingReservationClient.Status.RESERVED);
        assertThat(reserveCalls.get()).isEqualTo(2);
        assertThat(authCalls.get()).isEqualTo(2);
        assertThat(methodBody.get("PUT /internal/payment-reservations/" + transaction))
                .contains("\"invoiceId\":\"" + invoice + "\"", "\"tenantUserId\":\"" + tenant + "\"");
    }

    @Test
    void doesNotRetry403AndMapsConflictAndTemporaryFailure() {
        billingStatus = 403;
        assertThatThrownBy(() -> transport.reserve(new BillingReservationClient.Request(invoice, transaction, tenant, 1, "VND")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("403");
        assertThat(reserveCalls.get()).isEqualTo(1);
        billingStatus = 409;
        assertThatThrownBy(() -> transport.reserve(new BillingReservationClient.Request(invoice, transaction, tenant, 1, "VND")))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        billingStatus = 503;
        assertThatThrownBy(() -> transport.reserve(new BillingReservationClient.Request(invoice, transaction, tenant, 1, "VND")))
                .isInstanceOf(BillingReservationClient.Unavailable.class);
        billingStatus = 302;
        assertThatThrownBy(() -> transport.reserve(new BillingReservationClient.Request(invoice, transaction, tenant, 1, "VND")))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(redirectCalls.get()).isZero();
    }

    @Test
    void billingRequestHasFiniteTimeout() {
        billingDelayMillis = 5500;
        assertThatThrownBy(() -> transport.reserve(new BillingReservationClient.Request(invoice, transaction, tenant, 1, "VND")))
                .isInstanceOf(BillingReservationClient.Unavailable.class);
    }

    @Test
    void validatesEveryAckFieldAndUsesReadOnlyLookupAfterLostApplyResponse() {
        UUID event = UUID.randomUUID();
        UUID application = UUID.randomUUID();
        String payload = "{\"eventId\":\"" + event + "\",\"eventType\":\"PaymentSucceeded\",\"schemaVersion\":1"
                + ",\"paymentTransactionId\":\"" + transaction + "\",\"invoiceId\":\"" + invoice
                + "\",\"propertyId\":\"" + UUID.randomUUID() + "\",\"reservationId\":\"" + reservation
                + "\",\"amount\":7000,\"currency\":\"VND\",\"provider\":\"PAYOS\",\"orderCode\":100"
                + ",\"paymentLinkId\":\"" + UUID.randomUUID().toString().replace("-", "")
                + "\",\"providerReference\":null,\"verifiedAt\":\"2026-12-10T00:00:00Z\"}";
        ackBody = "{\"eventId\":\"" + event + "\",\"paymentTransactionId\":\"" + transaction
                + "\",\"applicationId\":\"" + application + "\",\"invoiceId\":\"" + invoice
                + "\",\"reservationId\":\"" + reservation + "\",\"appliedAmount\":7000"
                + ",\"currency\":\"VND\",\"appliedAt\":\"2026-12-10T00:00:01\"}";
        billingStatus = 200;
        var ack = transport.deliver(event, payload);
        assertThat(BillingWorkloadTransport.validAck(payload, event, ack)).isTrue();
        assertThat(ackCalls.get()).isZero();
        assertThat(methodToken.get("POST /internal/online-payment-applications"))
                .startsWith("Bearer token-payment-outbox-");

        billingStatus = 0; // The apply may have committed, but its HTTP response is lost.
        var recovered = transport.deliver(event, payload);
        assertThat(BillingWorkloadTransport.validAck(payload, event, recovered)).isTrue();
        assertThat(ackCalls.get()).isEqualTo(1);
        assertThat(methodToken.get("GET /internal/online-payment-applications/" + event))
                .startsWith("Bearer token-payment-outbox-");

        var wrong = new BillingWorkloadTransport.BillingAck(ack.eventId(), ack.paymentTransactionId(),
                ack.applicationId(), UUID.randomUUID(), ack.reservationId(), ack.appliedAmount(), ack.currency(), ack.appliedAt());
        assertThat(BillingWorkloadTransport.validAck(payload, event, wrong)).isFalse();
        assertThat(BillingWorkloadTransport.validAck(payload, event, new BillingWorkloadTransport.BillingAck(
                UUID.randomUUID(), ack.paymentTransactionId(), ack.applicationId(), ack.invoiceId(), ack.reservationId(),
                ack.appliedAmount(), ack.currency(), ack.appliedAt()))).isFalse();
        assertThat(BillingWorkloadTransport.validAck(payload, event, new BillingWorkloadTransport.BillingAck(
                ack.eventId(), UUID.randomUUID(), ack.applicationId(), ack.invoiceId(), ack.reservationId(),
                ack.appliedAmount(), ack.currency(), ack.appliedAt()))).isFalse();
        assertThat(BillingWorkloadTransport.validAck(payload, event, new BillingWorkloadTransport.BillingAck(
                ack.eventId(), ack.paymentTransactionId(), null, ack.invoiceId(), ack.reservationId(),
                ack.appliedAmount(), ack.currency(), ack.appliedAt()))).isFalse();
        assertThat(BillingWorkloadTransport.validAck(payload, event, new BillingWorkloadTransport.BillingAck(
                ack.eventId(), ack.paymentTransactionId(), ack.applicationId(), ack.invoiceId(), UUID.randomUUID(),
                ack.appliedAmount(), ack.currency(), ack.appliedAt()))).isFalse();
        assertThat(BillingWorkloadTransport.validAck(payload, event, new BillingWorkloadTransport.BillingAck(
                ack.eventId(), ack.paymentTransactionId(), ack.applicationId(), ack.invoiceId(), ack.reservationId(),
                ack.appliedAmount() + 1, ack.currency(), ack.appliedAt()))).isFalse();
        assertThat(BillingWorkloadTransport.validAck(payload, event, new BillingWorkloadTransport.BillingAck(
                ack.eventId(), ack.paymentTransactionId(), ack.applicationId(), ack.invoiceId(), ack.reservationId(),
                ack.appliedAmount(), "USD", ack.appliedAt()))).isFalse();
        assertThat(BillingWorkloadTransport.validAck(payload, event, new BillingWorkloadTransport.BillingAck(
                ack.eventId(), ack.paymentTransactionId(), ack.applicationId(), ack.invoiceId(), ack.reservationId(),
                ack.appliedAmount(), ack.currency(), null))).isFalse();
    }

    private String reservationResponse(String status) {
        return "{\"reservationId\":\"" + reservation + "\",\"request\":{\"invoiceId\":\"" + invoice
                + "\",\"paymentTransactionId\":\"" + transaction + "\",\"tenantUserId\":\"" + tenant
                + "\",\"amount\":7000,\"currency\":\"VND\"},\"status\":\"" + status
                + "\",\"createdAt\":null,\"resolvedAt\":null,\"resolutionReason\":null,\"reservedAmount\":7000}";
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = (body == null ? "{}" : body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) { output.write(bytes); }
    }
}
