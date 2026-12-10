package com.rental.payment.integration;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Authenticated Payment-to-Billing transport. Every operation uses its contract-specific workload identity. */
@Component
final class BillingWorkloadTransport implements BillingReservationClient, PaymentVerificationOutbox.Delivery {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    record BillingAck(UUID eventId, UUID paymentTransactionId, UUID applicationId, UUID invoiceId,
                      UUID reservationId, long appliedAmount, String currency, LocalDateTime appliedAt) {}

    private record ReservationBody(UUID invoiceId, UUID tenantUserId, long amount, String currency) {}
    private record PrepareBody(UUID reservationId) {}
    private record ReleaseBody(UUID reservationId, UUID paymentTransactionId, TerminalStatus status,
                               long amountReceived, String evidenceReference) {}
    private record ApiRequest(UUID invoiceId, UUID paymentTransactionId, UUID tenantUserId, long amount,
                              String currency) {}
    private record ApiReservation(UUID reservationId, ApiRequest request, Status status, String createdAt,
                                  String resolvedAt, String resolutionReason, long reservedAmount) {}
    private record ApiAck(UUID eventId, UUID paymentTransactionId, UUID applicationId, UUID invoiceId,
                          UUID reservationId, long appliedAmount, String currency, String appliedAt) {}
    private record PaymentEvent(UUID eventId, String eventType, int schemaVersion, UUID paymentTransactionId,
                                UUID invoiceId, UUID propertyId, UUID reservationId, long amount, String currency,
                                String provider, long orderCode, String paymentLinkId, String providerReference,
                                String verifiedAt) {}

    private final URI billingBaseUri;
    private final PaymentWorkloadTokenProvider tokens;
    private final HttpClient http;

    @Autowired
    BillingWorkloadTransport(
            @Value("${BILLING_BASE_URL:http://localhost:8084}") String billingBaseUrl,
            PaymentWorkloadTokenProvider tokens) {
        this(billingBaseUrl, tokens, HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    BillingWorkloadTransport(String billingBaseUrl, PaymentWorkloadTokenProvider tokens, HttpClient http) {
        this.billingBaseUri = validateBaseUri(billingBaseUrl);
        this.tokens = tokens;
        this.http = http;
    }

    @Override
    public Reservation reserve(Request request) throws Unavailable {
        String body = json(new ReservationBody(request.invoiceId(), request.tenantUserId(), request.amount(), request.currency()));
        return reservation(sendReservation(PaymentWorkloadTokenProvider.Client.CHECKOUT, "PUT",
                "/internal/payment-reservations/" + request.paymentTransactionId(), body, false));
    }

    @Override
    public Optional<Reservation> find(UUID transactionId) throws Unavailable {
        return find(transactionId, PaymentWorkloadTokenProvider.Client.CHECKOUT);
    }

    @Override
    public Optional<Reservation> findForReconciliation(UUID transactionId) throws Unavailable {
        return find(transactionId, PaymentWorkloadTokenProvider.Client.RECONCILIATION);
    }

    private Optional<Reservation> find(UUID transactionId, PaymentWorkloadTokenProvider.Client client) {
        var response = sendReservation(client, "GET", "/internal/payment-reservations/" + transactionId, null, true);
        return response == null ? Optional.empty() : Optional.of(reservation(response));
    }

    @Override
    public Reservation prepareCheckout(UUID transactionId, UUID reservationId) throws Unavailable {
        String body = json(new PrepareBody(reservationId));
        return reservation(sendReservation(PaymentWorkloadTokenProvider.Client.CHECKOUT, "POST",
                "/internal/payment-reservations/" + transactionId + "/prepare", body, false));
    }

    @Override
    public Reservation releaseAfterVerifiedClosure(UUID transactionId, Release release) throws Unavailable {
        String body = json(new ReleaseBody(release.reservationId(), release.paymentTransactionId(), release.status(),
                release.amountReceived(), release.evidenceReference()));
        return reservation(sendReservation(PaymentWorkloadTokenProvider.Client.RECONCILIATION, "POST",
                "/internal/payment-reservations/" + transactionId + "/release", body, false));
    }

    @Override
    public BillingAck deliver(UUID eventId, String payload) {
        PaymentEvent event = parse(payload, PaymentEvent.class);
        if (event.eventId() == null || !event.eventId().equals(eventId)) {
            throw new PermanentFailure(400, "PAYMENT_EVENT_ID_MISMATCH");
        }
        try {
            return ack(send(PaymentWorkloadTokenProvider.Client.OUTBOX, "POST",
                    "/internal/online-payment-applications", payload, false));
        } catch (Unavailable lostResponse) {
            // The Billing transaction may have committed before the HTTP response was lost.
            try {
                var persisted = findAck(eventId);
                if (persisted.isPresent()) {
                    validateAck(event, persisted.get());
                    return persisted.get();
                }
            } catch (RuntimeException ignored) {
                // Keep the original retryable delivery failure; never infer success from an unavailable lookup.
            }
            throw lostResponse;
        }
    }

    Optional<BillingAck> findAck(UUID eventId) {
        var response = send(PaymentWorkloadTokenProvider.Client.OUTBOX, "GET",
                "/internal/online-payment-applications/" + eventId, null, true);
        return response == null ? Optional.empty() : Optional.of(ack(response));
    }

    static boolean validAck(String payload, BillingAck ack) {
        try {
            validateAck(parse(payload, PaymentEvent.class), ack);
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    static boolean validAck(String payload, UUID expectedEventId, BillingAck ack) {
        try {
            PaymentEvent event = parse(payload, PaymentEvent.class);
            if (!expectedEventId.equals(event.eventId())) return false;
            validateAck(event, ack);
            return true;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static void validateAck(PaymentEvent event, BillingAck ack) {
        if (event == null || ack == null || !"PaymentSucceeded".equals(event.eventType()) || event.schemaVersion() != 1
                || event.eventId() == null || !event.eventId().equals(ack.eventId())
                || event.paymentTransactionId() == null || !event.paymentTransactionId().equals(ack.paymentTransactionId())
                || event.invoiceId() == null || !event.invoiceId().equals(ack.invoiceId())
                || event.reservationId() == null || !event.reservationId().equals(ack.reservationId())
                || event.amount() <= 0 || event.amount() != ack.appliedAmount()
                || !"VND".equals(event.currency()) || !event.currency().equals(ack.currency())
                || ack.applicationId() == null || ack.appliedAt() == null) {
            throw new PermanentFailure(502, "BILLING_ACK_INVALID");
        }
    }

    private String send(PaymentWorkloadTokenProvider.Client client, String method, String path,
                        String body, boolean notFoundIsEmpty) {
        for (int attempt = 0; attempt < 2; attempt++) {
            PaymentWorkloadTokenProvider.AccessToken token;
            try {
                token = tokens.token(client);
            } catch (PaymentWorkloadTokenProvider.WorkloadAuthenticationException ex) {
                throw new Unavailable(ex);
            }
            HttpRequest.Builder builder = HttpRequest.newBuilder(billingBaseUri.resolve(path))
                    .timeout(REQUEST_TIMEOUT).header("Authorization", "Bearer " + token.value())
                    .header("Accept", "application/json");
            if (body == null) builder.method(method, HttpRequest.BodyPublishers.noBody());
            else builder.header("Content-Type", "application/json; charset=UTF-8")
                    .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            HttpResponse<String> response;
            try {
                response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new Unavailable(ex);
            } catch (IOException ex) {
                throw new Unavailable(ex);
            }
            if (response.statusCode() == 401 && attempt == 0) {
                tokens.invalidate(client, token.value());
                continue; // Identical method, URI, body and idempotency identity.
            }
            if (response.statusCode() == 404 && notFoundIsEmpty) return null;
            if (response.statusCode() >= 200 && response.statusCode() < 300) return response.body();
            if (response.statusCode() == 401 || response.statusCode() == 408 || response.statusCode() == 429
                    || response.statusCode() == 503 || response.statusCode() >= 500) {
                throw new Unavailable();
            }
            throw new PermanentFailure(response.statusCode(), safeCode(response.body()));
        }
        throw new Unavailable();
    }

    private String sendReservation(PaymentWorkloadTokenProvider.Client client, String method, String path,
                                   String body, boolean notFoundIsEmpty) {
        try {
            return send(client, method, path, body, notFoundIsEmpty);
        } catch (PermanentFailure ex) {
            throw new ResponseStatusException(HttpStatusCode.valueOf(ex.status), ex.getMessage());
        }
    }

    private static String safeCode(String body) {
        try {
            String code = JSON.readTree(body).path("code").asString("");
            return code.matches("[A-Z0-9_]{1,80}") ? code : "BILLING_REQUEST_REJECTED";
        } catch (RuntimeException ex) {
            return "BILLING_REQUEST_REJECTED";
        }
    }

    private static Reservation reservation(String body) {
        ApiReservation value = parse(body, ApiReservation.class);
        if (value.reservationId() == null || value.request() == null || value.status() == null) {
            throw new Unavailable();
        }
        var request = new Request(value.request().invoiceId(), value.request().paymentTransactionId(),
                value.request().tenantUserId(), value.request().amount(), value.request().currency());
        return new Reservation(value.reservationId(), request, value.status(), value.resolutionReason());
    }

    private static BillingAck ack(String body) {
        ApiAck value = parse(body, ApiAck.class);
        try {
            return new BillingAck(value.eventId(), value.paymentTransactionId(), value.applicationId(), value.invoiceId(),
                    value.reservationId(), value.appliedAmount(), value.currency(), LocalDateTime.parse(value.appliedAt()));
        } catch (RuntimeException ex) {
            throw new PermanentFailure(502, "BILLING_ACK_INVALID");
        }
    }

    private static <T> T parse(String body, Class<T> type) {
        try { return JSON.readValue(body, type); }
        catch (RuntimeException ex) { throw new Unavailable(ex); }
    }

    private static String json(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (RuntimeException ex) { throw new IllegalStateException("Cannot encode Billing request", ex); }
    }

    private static URI validateBaseUri(String value) {
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            boolean loopbackHttp = "http".equalsIgnoreCase(scheme)
                    && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "::1".equals(host));
            if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || uri.getPath() != null && !uri.getPath().isEmpty() && !"/".equals(uri.getPath())
                    || !("https".equalsIgnoreCase(scheme) || loopbackHttp)) throw new IllegalArgumentException();
            return URI.create(uri.toString().endsWith("/") ? uri.toString() : uri + "/");
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid Billing internal base URL");
        }
    }

    static final class PermanentFailure extends RuntimeException {
        final int status;
        PermanentFailure(int status, String code) { super(code); this.status = status; }
    }
}
