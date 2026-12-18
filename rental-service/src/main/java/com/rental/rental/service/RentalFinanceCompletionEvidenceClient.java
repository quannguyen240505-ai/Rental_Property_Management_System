package com.rental.rental.service;
import com.rental.rental.dto.BillingSettlementVerificationResponse;
import com.rental.rental.dto.PaymentSettlementVerificationResponse;
import java.util.UUID;
public interface RentalFinanceCompletionEvidenceClient {
    VerifiedCompletion verifyForCompletion(UUID settlementId);
    /*
     * The trusted adapter must verify that Billing and Payment
     * obligations are final, confirmed and cannot be reversed
     * while finance completion is being committed.
     */
    record VerifiedCompletion(
            BillingSettlementVerificationResponse billing,
            PaymentSettlementVerificationResponse payment,
            boolean obligationsConfirmedAndFinal
    ) {}
}
