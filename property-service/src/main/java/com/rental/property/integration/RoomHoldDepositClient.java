package com.rental.property.integration;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import com.rental.property.dto.response.ApprovalReadinessResponse.Reason;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

import static com.rental.property.integration.PropertyWorkloadTokenClient.Client.HOLD_APPROVAL;

@Component
public class RoomHoldDepositClient {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .build();

    private final PropertyWorkloadHttp http = new PropertyWorkloadHttp();
    private final URI payment;
    private final PropertyWorkloadTokenClient tokens;

    public RoomHoldDepositClient(
            @Value("${WORKLOAD_PROPERTY_HOLD_APPROVAL_AUTH_BASE_URL:http://localhost:8081}") String authBase,
            @Value("${WORKLOAD_PROPERTY_HOLD_APPROVAL_PAYMENT_BASE_URL:http://localhost:8089}") String paymentBase,
            @Value("${WORKLOAD_PROPERTY_HOLD_APPROVAL_CLIENT_SECRET:}") String secret) {
        payment = PropertyWorkloadHttp.baseUri(paymentBase);
        tokens = secret.isBlank() ? null : new PropertyWorkloadTokenClient(authBase,
                Map.of(HOLD_APPROVAL, secret), http, Clock.systemUTC());
    }

    public record Receipt(UUID receiptId, String receiptReference, UUID holdId, UUID propertyId,
                          UUID roomId, UUID customerId, Long amount, Status status, Boolean eligible, Reason reasonCode) {}

    public enum Status {
        REPORTED, CUSTOMER_CONFIRMED, OWNER_VERIFIED, RECONCILED, TRANSFERRED, CANCELLED
    }

    public Optional<Receipt> read(UUID holdId) {
        if (tokens == null) throw unavailable();

        PropertyWorkloadHttp.Reply response;
        try {
            String token = tokens.token(HOLD_APPROVAL);
            response = http.send(HttpRequest.newBuilder(payment.resolve("/internal/room-holds/" + holdId + "/deposit-approval"))
                    .timeout(PropertyWorkloadHttp.TIMEOUT)
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/json")
                    .GET().build(), 8192);
            if (response.status() == 401) tokens.invalidate(HOLD_APPROVAL, token);
        } catch (PropertyWorkloadHttp.Failure ex) {
            throw unavailable();
        }

        if (response.status() == 404 && "HOLD_DEPOSIT_NOT_FOUND".equals(missingCode(response.body()))) {
            return Optional.empty();
        }
        if (response.status() != 200) throw unavailable();

        Receipt receipt;
        try {
            receipt = JSON.readValue(response.body(), Receipt.class);
        } catch (RuntimeException ex) {
            throw unavailable();
        }
        if (receipt == null || receipt.receiptId() == null
                || receipt.holdId() == null || receipt.propertyId() == null || receipt.roomId() == null
                || receipt.customerId() == null || receipt.amount() == null || receipt.status() == null
                || receipt.eligible() == null || receipt.reasonCode() == null || !validDecision(receipt)) {
            throw unavailable();
        }
        return Optional.of(receipt);
    }

    private static boolean validDecision(Receipt receipt) {
        if (receipt.eligible()) {
            String reference = receipt.receiptReference();
            return receipt.reasonCode() == Reason.ELIGIBLE && receipt.status() == Status.OWNER_VERIFIED
                    && receipt.amount() > 0 && reference != null && !reference.isBlank()
                    && reference.equals(reference.trim()) && reference.length() <= 100;
        }
        return switch (receipt.reasonCode()) {
            case RECEIPT_NOT_OWNER_VERIFIED, CUSTOMER_CONFIRMATION_REQUIRED, CASH_HANDOVER_REQUIRED,
                    CASH_HANDOVER_NOT_RECONCILED, UNKNOWN_COLLECTOR_ROLE, RECEIPT_NOT_USABLE -> true;
            default -> false;
        };
    }

    private static String missingCode(String body) {
        try {
            return JSON.readTree(body).path("code").asText();
        } catch (RuntimeException ex) {
            return "";
        }
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Payment receipt verification unavailable");
    }
}
