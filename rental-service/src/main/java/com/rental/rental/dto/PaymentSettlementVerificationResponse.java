package com.rental.rental.dto;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
public record PaymentSettlementVerificationResponse(
        UUID settlementId,
        UUID checkoutId,
        UUID contractId,
        Long refundPaidAmount,
        Long additionalPaidAmount,
        String refundStatus,
        String additionalPaymentStatus,
        List<String> refundEvidenceReferences,
        List<String> paymentEvidenceReferences,
        Instant verifiedAt
) {}
