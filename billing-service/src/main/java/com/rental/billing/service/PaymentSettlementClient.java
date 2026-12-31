package com.rental.billing.service;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Read-only trusted Payment evidence transport. No financial writes. */
@Component
public class PaymentSettlementClient {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final String CLIENT = "billing-settlement-payment";
    private static final String AUDIENCE = "payment-service";
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final String authUrl;
    private final String paymentUrl;
    private final String secret;
    private final boolean enabled;

    public PaymentSettlementClient(@Value("${auth.base-url}") String authUrl,
            @Value("${payment.base-url:http://localhost:8089}") String paymentUrl,
            @Value("${WORKLOAD_BILLING_SETTLEMENT_PAYMENT_CLIENT_SECRET:}") String secret,
            @Value("${billing.settlement.payment.enabled:false}") boolean enabled) {
        this.authUrl = authUrl;
        this.paymentUrl = paymentUrl;
        this.secret = secret;
        this.enabled = enabled;
    }

    public record Evidence(UUID sourceReceiptId, UUID contractId, UUID holdId, UUID roomId,
            UUID propertyId, UUID customerId, Long amount, String status, Boolean eligible, String reason) {}
    public record ConfirmationProof(UUID id, UUID operationId, String obligation, Long amount,
            String method, String evidenceReference, Instant actualAt) {}
    public record Verification(UUID settlementId, UUID checkoutId, UUID contractId,
            Long refundPaidAmount, Long additionalPaidAmount, String refundStatus, String additionalPaymentStatus,
            List<String> refundEvidenceReferences, List<String> paymentEvidenceReferences, Instant verifiedAt,
            Boolean cancellationFenced, UUID cancellationFenceId, Boolean pendingFinancialOperations,
            Boolean refundEvidenceFinalized, Boolean additionalPaymentEvidenceFinalized,
            ConfirmationProof refundProof, ConfirmationProof additionalPaymentProof) {}

    public Evidence deposit(UUID receiptId) {
        var evidence = call("GET", "/internal/deposits/" + required(receiptId) + "/verification",
                "payment.deposits.read", null, Evidence.class);
        if (!receiptId.equals(evidence.sourceReceiptId()) || evidence.roomId() == null
                || evidence.propertyId() == null || evidence.customerId() == null || evidence.amount() == null
                || evidence.amount() <= 0 || evidence.status() == null || evidence.eligible() == null
                || (evidence.eligible() && (!"OWNER_VERIFIED".equals(evidence.status()) || evidence.reason() != null))
                || (!evidence.eligible() && (evidence.reason() == null || evidence.reason().isBlank()))) throw invalid();
        return evidence;
    }
    public Verification verification(UUID settlementId) {
        var v = call("GET", "/internal/settlements/" + required(settlementId) + "/payment-verification",
                "payment.refunds.read", null, Verification.class);
        return validateVerification(settlementId, v);
    }

    public record Plan(UUID settlementId, UUID checkoutId, UUID contractId, long refundDue, long additionalDue) {}
    public record Fence(UUID cancellationFenceId) {}

    /** Only call after Billing has persisted a valid hold and finalized the approved ledger. */
    public Verification registerPlan(Plan plan) {
        var v = validateVerification(plan.settlementId(), call("PUT", "/internal/settlements/" + required(plan.settlementId()) + "/payment-plan",
                "payment.settlements.plan.write", plan, Verification.class));
        if (!plan.checkoutId().equals(v.checkoutId()) || !plan.contractId().equals(v.contractId())) throw invalid();
        return v;
    }
    public record FencedPlan(UUID cancellationFenceId, Plan plan) {}
    public Verification fencePlan(Plan plan, UUID fenceId) {
        return validateVerification(plan.settlementId(),call("PUT", "/internal/settlements/"+required(plan.settlementId())+"/cancellation-fence",
                "payment.settlements.cancel",new FencedPlan(required(fenceId),plan),Verification.class));
    }
    public Verification fence(UUID settlementId, UUID fenceId) {
        var v = validateVerification(settlementId, call("PUT", "/internal/settlements/" + required(settlementId) + "/cancellation-fence",
                "payment.settlements.cancel", new Fence(required(fenceId)), Verification.class));
        if (!Boolean.TRUE.equals(v.cancellationFenced()) || !fenceId.equals(v.cancellationFenceId())
                || Boolean.TRUE.equals(v.pendingFinancialOperations())) throw invalid();
        return v;
    }
    private static Verification validateVerification(UUID settlementId, Verification v) {
        if (!settlementId.equals(v.settlementId()) || v.checkoutId() == null || v.contractId() == null
                || !nonnegative(v.refundPaidAmount(), v.additionalPaidAmount())
                || v.refundStatus() == null || v.additionalPaymentStatus() == null || v.verifiedAt() == null
                || v.refundEvidenceReferences() == null || v.paymentEvidenceReferences() == null
                || v.cancellationFenced() == null || v.pendingFinancialOperations() == null
                || v.refundEvidenceFinalized() == null || v.additionalPaymentEvidenceFinalized() == null
                || v.cancellationFenced() != (v.cancellationFenceId() != null)) throw invalid();
        return v;
    }

    private <T> T call(String method, String path, String scope, Object payload, Class<T> type) {
        if (!enabled || secret == null || secret.isBlank()) throw unavailable();
        try {
            var uri = endpoint(paymentUrl).resolve(path);
            var builder = HttpRequest.newBuilder(uri).timeout(TIMEOUT).header("Accept", "application/json")
                    .header("Authorization", "Bearer " + token(scope));
            if (payload == null) builder.method(method, HttpRequest.BodyPublishers.noBody());
            else builder.header("Content-Type", "application/json").method(method,
                    HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload), StandardCharsets.UTF_8));
            var response = send(builder.build());
            int code = response.statusCode();
            if (code == 404 || code == 409) {
                throw new ResponseStatusException(HttpStatus.valueOf(code), "PAYMENT_SETTLEMENT_REJECTED");
            }
            if (code != 200) throw unavailable();
            var value = JSON.readValue(response.body(), type);
            if (value == null) throw invalid();
            return value;
        } catch (ResponseStatusException ex) { throw ex; }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw unavailable(); }
        catch (IOException | RuntimeException ex) { throw unavailable(); }
    }

    // One narrowly scoped token per call. No automatic write retry after uncertain response.
    private String token(String scope) throws IOException, InterruptedException {
        String credentials = CLIENT + ":" + URLEncoder.encode(secret, StandardCharsets.UTF_8);
        var response = send(HttpRequest.newBuilder(endpoint(authUrl).resolve("/oauth2/token")).timeout(TIMEOUT)
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials&audience=" + AUDIENCE
                        + "&scope=" + scope)).build());
        if (response.statusCode() != 200) throw unavailable();
        var body = JSON.readTree(response.body());
        var token = body.path("access_token").asString("");
        long expires = body.path("expires_in").asLong(0);
        if (token.isBlank() || !"Bearer".equalsIgnoreCase(body.path("token_type").asString(""))
                || !scope.equals(body.path("scope").asString("")) || expires <= 0 || expires > 3600) throw unavailable();
        return token;
    }
    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
    private static URI endpoint(String base) {
        URI uri = URI.create(base);
        String host = uri.getHost();
        boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
        if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !("https".equalsIgnoreCase(uri.getScheme()) || (loopback && "http".equalsIgnoreCase(uri.getScheme())))) {
            throw unavailable();
        }
        return uri;
    }
    private static UUID required(UUID value) { return java.util.Objects.requireNonNull(value); }
    private static boolean nonnegative(Long... amounts) {
        for (Long amount : amounts) if (amount == null || amount < 0) return false;
        return true;
    }
    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "INVALID_PAYMENT_SETTLEMENT_RESPONSE");
    }
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_SETTLEMENT_UNAVAILABLE");
    }
}
