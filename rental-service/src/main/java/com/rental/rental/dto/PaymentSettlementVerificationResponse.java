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
        Instant verifiedAt,
        Boolean cancellationFenced,
        UUID cancellationFenceId,
        Boolean pendingFinancialOperations,
        Boolean refundEvidenceFinalized,
        Boolean additionalPaymentEvidenceFinalized
) {
    /*
     * Compatibility constructor for existing test fixtures.
     * Trusted adapters must reject missing verification metadata.
     */
    public PaymentSettlementVerificationResponse(
            UUID settlementId,
            UUID checkoutId,
            UUID contractId,
            Long refundPaidAmount,
            Long additionalPaidAmount,
            String refundStatus,
            String additionalPaymentStatus,
            List<String> refundEvidenceReferences,
            List<String> paymentEvidenceReferences,
            Instant verifiedAt) {
        this(
                settlementId,
                checkoutId,
                contractId,
                refundPaidAmount,
                additionalPaidAmount,
                refundStatus,
                additionalPaymentStatus,
                refundEvidenceReferences,
                paymentEvidenceReferences,
                verifiedAt,
                null,
                null,
                null,
                null,
                null);
    }
}
