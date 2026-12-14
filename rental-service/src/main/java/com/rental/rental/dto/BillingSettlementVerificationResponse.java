package com.rental.rental.dto;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
public record BillingSettlementVerificationResponse(
        UUID settlementId,
        UUID checkoutId,
        UUID contractId,
        String settlementStatus,
        Long debtOffsetAmount,
        Long deductionOffsetAmount,
        Long refundDueAmount,
        Long additionalDueAmount,
        Long outstandingAmount,
        List<String> billingLedgerReferences,
        UUID depositApplyAckId,
        Boolean releaseAllowed,
        Instant financeCompletedAt,
        Boolean cancellationFenced,
        UUID cancellationFenceId,
        Boolean pendingFinancialOperations,
        Boolean ledgerFinalized
) {
    /*
     * Compatibility constructor for existing test fixtures.
     * Missing finality fields never authorize a trusted operation.
     */
    public BillingSettlementVerificationResponse(
            UUID settlementId,
            UUID checkoutId,
            UUID contractId,
            String settlementStatus,
            Long debtOffsetAmount,
            Long deductionOffsetAmount,
            Long refundDueAmount,
            Long additionalDueAmount,
            Long outstandingAmount,
            List<String> billingLedgerReferences,
            UUID depositApplyAckId,
            Boolean releaseAllowed,
            Instant financeCompletedAt) {
        this(
                settlementId,
                checkoutId,
                contractId,
                settlementStatus,
                debtOffsetAmount,
                deductionOffsetAmount,
                refundDueAmount,
                additionalDueAmount,
                outstandingAmount,
                billingLedgerReferences,
                depositApplyAckId,
                releaseAllowed,
                financeCompletedAt,
                null,
                null,
                null,
                null);
    }
}
