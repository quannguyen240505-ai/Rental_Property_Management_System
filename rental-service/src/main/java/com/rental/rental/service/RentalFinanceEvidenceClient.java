package com.rental.rental.service;
import com.rental.rental.dto.BillingSettlementVerificationResponse;
import com.rental.rental.dto.PaymentSettlementVerificationResponse;
import java.util.UUID;
public interface RentalFinanceEvidenceClient {
    VerifiedEvidence verifyForApply(UUID settlementId);
    VerifiedEvidence verifyForRelease(UUID settlementId);
    /*
     * These flags must be derived by a trusted verification
     * adapter, never from the incoming API request.
     *
     * A release requires a durable cancellation fence across
     * Billing and Payment, not merely a momentary zero balance.
     */
    record VerifiedEvidence(
            BillingSettlementVerificationResponse billing,
            PaymentSettlementVerificationResponse payment,
            boolean confirmedOffsetsAndRefund,
            boolean cancellationFenced,
            boolean noFinancialImpactOrPendingOperations
    ) {}
}
