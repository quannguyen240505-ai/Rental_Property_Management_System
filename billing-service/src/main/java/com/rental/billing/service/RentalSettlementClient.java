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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Wire contract pinned to Rental checkpoint 9024fa8. No financial orchestration here. */
@Component
public class RentalSettlementClient {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final String CLIENT = "billing-settlement-rental";
    private static final String AUDIENCE = "rental-service";
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final String authUrl;
    private final String rentalUrl;
    private final String secret;
    private final boolean enabled;

    public RentalSettlementClient(@Value("${auth.base-url}") String authUrl,
            @Value("${rental.base-url:http://localhost:8083}") String rentalUrl,
            @Value("${WORKLOAD_BILLING_SETTLEMENT_RENTAL_CLIENT_SECRET:}") String secret,
            @Value("${billing.settlement.rental.enabled:false}") boolean enabled) {
        this.authUrl = authUrl;
        this.rentalUrl = rentalUrl;
        this.secret = secret;
        this.enabled = enabled;
    }

    public record CheckoutContext(UUID checkoutId, UUID contractId, UUID roomId, UUID propertyId,
            UUID tenantUserId, String checkoutDate, Boolean usedRoomOnCheckoutDate,
            String contractStatus, String handoverConfirmedAt) {}
    public record ReceiptBalance(UUID sourceReceiptId, Long appliedAmount, Long remainingAmount) {}
    public record DepositBalance(UUID contractId, Long balanceVersion, String currency,
            Long totalAppliedAmount, Long heldAmount, Long consumedAmount, Long refundedAmount,
            Long availableAmount, List<ReceiptBalance> receipts) {}
    public record ReceiptAllocation(UUID sourceReceiptId, long amount) {}
    public record HoldRequest(UUID operationId, UUID checkoutId, long expectedBalanceVersion,
            long amount, List<ReceiptAllocation> receipts) {}
    public record ApplyRequest(UUID operationId, UUID checkoutId, long expectedBalanceVersion,
            long debtOffsetAmount, long deductionOffsetAmount, long refundPaidAmount,
            List<String> billingLedgerReferences, List<String> paymentEvidenceReferences) {}
    public record ReleaseRequest(UUID operationId, UUID checkoutId, long expectedBalanceVersion) {}
    public record CompletionRequest(UUID operationId, UUID checkoutId, UUID settlementId) {}
    public record Ack(UUID ackId, UUID operationId, UUID settlementId, UUID contractId,
            String status, Long amount, String committedAt) {}

    public CheckoutContext checkout(UUID contractId) {
        var result = call("GET", path(contractId, "/checkout-context"), "rental.settlement.read", null,
                CheckoutContext.class);
        if (!contractId.equals(result.contractId()) || result.checkoutId() == null || result.roomId() == null
                || result.propertyId() == null || result.tenantUserId() == null
                || result.usedRoomOnCheckoutDate() == null
                || !("ACTIVE".equals(result.contractStatus()) || "ENDED".equals(result.contractStatus()))) {
            throw invalid();
        }
        try {
            LocalDate.parse(result.checkoutDate());
            LocalDateTime.parse(result.handoverConfirmedAt());
        } catch (RuntimeException ex) { throw invalid(); }
        return result;
    }

    public DepositBalance balance(UUID contractId) {
        var result = call("GET", path(contractId, "/deposit-balance"), "rental.settlement.read", null,
                DepositBalance.class);
        if (!contractId.equals(result.contractId()) || !"VND".equals(result.currency())
                || !nonnegative(result.balanceVersion(), result.totalAppliedAmount(), result.heldAmount(),
                    result.consumedAmount(), result.refundedAmount(), result.availableAmount())
                || result.receipts() == null) throw invalid();
        try {
            long accounted = Math.addExact(Math.addExact(result.heldAmount(), result.consumedAmount()),
                    Math.addExact(result.refundedAmount(), result.availableAmount()));
            var ids = new java.util.HashSet<UUID>();
            long applied = 0, remaining = 0;
            for (var receipt : result.receipts()) {
                if (receipt == null || receipt.sourceReceiptId() == null || !ids.add(receipt.sourceReceiptId())
                        || !nonnegative(receipt.appliedAmount(), receipt.remainingAmount())
                        || receipt.remainingAmount() > receipt.appliedAmount()) throw invalid();
                applied = Math.addExact(applied, receipt.appliedAmount());
                remaining = Math.addExact(remaining, receipt.remainingAmount());
            }
            if (accounted != result.totalAppliedAmount() || applied != result.totalAppliedAmount()
                    || remaining != result.availableAmount()) throw invalid();
        } catch (ArithmeticException ex) { throw invalid(); }
        return result;
    }

    public Ack hold(UUID contractId, UUID settlementId, HoldRequest request) {
        return ack(call("PUT", holdPath(contractId, settlementId), "rental.settlement.allocate", request, Ack.class),
                contractId, settlementId, request.operationId(), "HELD", request.amount());
    }
    public Ack apply(UUID contractId, UUID settlementId, ApplyRequest request) {
        long amount = Math.addExact(Math.addExact(request.debtOffsetAmount(), request.deductionOffsetAmount()),
                request.refundPaidAmount());
        return ack(call("POST", holdPath(contractId, settlementId) + "/apply", "rental.settlement.allocate", request, Ack.class),
                contractId, settlementId, request.operationId(), "APPLIED", amount);
    }
    public Ack release(UUID contractId, UUID settlementId, ReleaseRequest request) {
        return ack(call("POST", holdPath(contractId, settlementId) + "/release", "rental.settlement.allocate", request, Ack.class),
                contractId, settlementId, request.operationId(), "RELEASED", null);
    }
    public Ack complete(UUID contractId, CompletionRequest request) {
        return ack(call("POST", path(contractId, "/finance-completion"), "rental.settlement.complete", request, Ack.class),
                contractId, request.settlementId(), request.operationId(), "COMPLETED", null);
    }
    public Ack operation(UUID contractId, UUID settlementId, UUID operationId) {
        return ack(call("GET", path(contractId, "/finance-operations/" + required(operationId)),
                "rental.settlement.read", null, Ack.class), contractId, settlementId, operationId, null, null);
    }

    private static Ack ack(Ack result, UUID contract, UUID settlement, UUID operation, String expected, Long amount) {
        if (result.ackId() == null || !required(contract).equals(result.contractId())
                || !required(settlement).equals(result.settlementId()) || !required(operation).equals(result.operationId())
                || result.status() == null || !List.of("HELD", "APPLIED", "RELEASED", "COMPLETED").contains(result.status())
                || (expected != null && !expected.equals(result.status()))
                || (amount != null && !amount.equals(result.amount()))
                || ("COMPLETED".equals(result.status()) ? result.amount() != null : !nonnegative(result.amount()))) throw invalid();
        try { Instant.parse(result.committedAt()); } catch (RuntimeException ex) { throw invalid(); }
        return result;
    }

    private <T> T call(String method, String path, String scope, Object payload, Class<T> type) {
        if (!enabled || secret == null || secret.isBlank()) throw unavailable();
        try {
            var uri = endpoint(rentalUrl).resolve(path);
            var builder = HttpRequest.newBuilder(uri).timeout(TIMEOUT).header("Accept", "application/json")
                    .header("Authorization", "Bearer " + token(scope));
            if (payload == null) builder.method(method, HttpRequest.BodyPublishers.noBody());
            else builder.header("Content-Type", "application/json").method(method,
                    HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload), StandardCharsets.UTF_8));
            var response = send(builder.build());
            int code = response.statusCode();
            if (code == 404 || code == 409) {
                throw new ResponseStatusException(HttpStatus.valueOf(code), "RENTAL_SETTLEMENT_REJECTED");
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
    private static String path(UUID contract, String suffix) { return "/internal/contracts/" + required(contract) + suffix; }
    private static String holdPath(UUID contract, UUID settlement) { return path(contract, "/deposit-holds/" + required(settlement)); }
    private static UUID required(UUID value) { return java.util.Objects.requireNonNull(value); }
    private static boolean nonnegative(Long... amounts) {
        for (Long amount : amounts) if (amount == null || amount < 0) return false;
        return true;
    }
    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "INVALID_RENTAL_SETTLEMENT_RESPONSE");
    }
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "RENTAL_SETTLEMENT_UNAVAILABLE");
    }
}
