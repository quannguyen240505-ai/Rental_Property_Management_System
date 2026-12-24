package com.rental.rental.integration;
import com.rental.rental.dto.BillingSettlementVerificationResponse;
import com.rental.rental.dto.PaymentSettlementVerificationResponse;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class TrustedRentalFinanceEvidenceAdapterTest {
    private final UUID settlementId = UUID.randomUUID();
    private final UUID checkoutId = UUID.randomUUID();
    private final UUID contractId = UUID.randomUUID();
    private final UUID fenceId = UUID.randomUUID();
    private final Instant verifiedAt =
            Instant.parse("2026-12-14T10:00:00Z");
    private HttpFinanceVerificationGateway gateway;
    private TrustedRentalFinanceEvidenceAdapter adapter;
    private String billingStatus;
    private Long debt;
    private Long deduction;
    private Long refundDue;
    private Long additionalDue;
    private Long outstanding;
    private List<String> ledgerReferences;
    private UUID applyAckId;
    private Boolean releaseAllowed;
    private Instant financeCompletedAt;
    private Boolean billingFenced;
    private UUID billingFenceId;
    private Boolean billingPending;
    private Boolean ledgerFinalized;
    private UUID paymentContractId;
    private Long refundPaid;
    private Long additionalPaid;
    private String refundStatus;
    private String additionalStatus;
    private List<String> refundReferences;
    private List<String> paymentReferences;
    private Boolean paymentFenced;
    private UUID paymentFenceId;
    private Boolean paymentPending;
    private Boolean refundFinalized;
    private Boolean additionalFinalized;
    @BeforeEach
    void setup() {
        gateway = mock(
                HttpFinanceVerificationGateway.class);
        adapter = new TrustedRentalFinanceEvidenceAdapter(
                gateway);
        billingStatus = "PROCESSING";
        debt = 200000L;
        deduction = 100000L;
        refundDue = 200000L;
        additionalDue = 0L;
        outstanding = 0L;
        ledgerReferences = List.of("ledger-1");
        applyAckId = null;
        releaseAllowed = false;
        financeCompletedAt = null;
        billingFenced = false;
        billingFenceId = null;
        billingPending = false;
        ledgerFinalized = true;
        paymentContractId = contractId;
        refundPaid = 200000L;
        additionalPaid = 0L;
        refundStatus = "CONFIRMED";
        additionalStatus = "NOT_REQUIRED";
        refundReferences = List.of("refund-1");
        paymentReferences = List.of();
        paymentFenced = false;
        paymentFenceId = null;
        paymentPending = false;
        refundFinalized = true;
        additionalFinalized = true;
    }
    private BillingSettlementVerificationResponse billing() {
        return new BillingSettlementVerificationResponse(
                settlementId,
                checkoutId,
                contractId,
                billingStatus,
                debt,
                deduction,
                refundDue,
                additionalDue,
                outstanding,
                ledgerReferences,
                applyAckId,
                releaseAllowed,
                financeCompletedAt,
                billingFenced,
                billingFenceId,
                billingPending,
                ledgerFinalized);
    }
    private PaymentSettlementVerificationResponse payment() {
        return new PaymentSettlementVerificationResponse(
                settlementId,
                checkoutId,
                paymentContractId,
                refundPaid,
                additionalPaid,
                refundStatus,
                additionalStatus,
                refundReferences,
                paymentReferences,
                verifiedAt,
                paymentFenced,
                paymentFenceId,
                paymentPending,
                refundFinalized,
                additionalFinalized);
    }
    private void publish() {
        when(gateway.billing(settlementId))
                .thenReturn(billing());
        when(gateway.payment(settlementId))
                .thenReturn(payment());
    }
    private void cancelled() {
        billingStatus = "CANCELLED";
        debt = 0L;
        deduction = 0L;
        ledgerReferences = List.of();
        releaseAllowed = true;
        billingFenced = true;
        billingFenceId = fenceId;
        paymentFenced = true;
        paymentFenceId = fenceId;
        refundPaid = 0L;
        additionalPaid = 0L;
        refundStatus = "CANCELLED";
        additionalStatus = "NOT_REQUIRED";
        refundReferences = List.of();
        paymentReferences = List.of();
    }
    private void ready() {
        billingStatus = "READY_FOR_COMPLETION";
        applyAckId = UUID.randomUUID();
    }
    @Test
    void confirmedApplyIsAccepted() {
        publish();
        var evidence =
                adapter.verifyForApply(settlementId);
        assertTrue(evidence.confirmedOffsetsAndRefund());
        assertFalse(evidence.cancellationFenced());
        assertFalse(
                evidence.noFinancialImpactOrPendingOperations());
    }
    @Test
    void applyMayPrecedeAdditionalPaymentCompletion() {
        additionalDue = 300000L;
        additionalStatus = "PENDING";
        additionalFinalized = false;
        publish();
        assertTrue(adapter.verifyForApply(
                settlementId).confirmedOffsetsAndRefund());
    }
    @Test
    void applyRejectsNonFinalLedger() {
        ledgerFinalized = false;
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForApply(settlementId));
    }
    @Test
    void applyRejectsPendingRefund() {
        refundStatus = "PENDING";
        refundFinalized = false;
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForApply(settlementId));
    }
    @Test
    void applyRejectsRefundAmountMismatch() {
        refundPaid = 100000L;
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForApply(settlementId));
    }
    @Test
    void applyRejectsMissingRefundReferences() {
        refundReferences = List.of();
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForApply(settlementId));
    }
    @Test
    void applyRejectsCancellationFence() {
        billingFenced = true;
        billingFenceId = fenceId;
        paymentFenced = true;
        paymentFenceId = fenceId;
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForApply(settlementId));
    }
    @Test
    void applyRejectsPendingFinancialOperations() {
        paymentPending = true;
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForApply(settlementId));
    }
    @Test
    void releaseAcceptsMatchingDurableCancellationFence() {
        cancelled();
        publish();
        var evidence =
                adapter.verifyForRelease(settlementId);
        assertTrue(evidence.cancellationFenced());
        assertTrue(
                evidence.noFinancialImpactOrPendingOperations());
        assertFalse(evidence.confirmedOffsetsAndRefund());
    }
    @Test
    void releaseRejectsDifferentFenceIds() {
        cancelled();
        paymentFenceId = UUID.randomUUID();
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForRelease(settlementId));
    }
    @Test
    void releaseRejectsMissingFenceIdentity() {
        cancelled();
        paymentFenceId = null;
        publish();
        assertThrows(
                FinanceEvidenceUnavailableException.class,
                () -> adapter.verifyForRelease(settlementId));
    }
    @Test
    void releaseRejectsPaymentWithoutFence() {
        cancelled();
        paymentFenced = false;
        paymentFenceId = null;
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForRelease(settlementId));
    }
    @Test
    void releaseRejectsConfirmedFinancialImpact() {
        cancelled();
        refundPaid = 1L;
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForRelease(settlementId));
    }
    @Test
    void releaseRejectsPendingFinancialOperations() {
        cancelled();
        billingPending = true;
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForRelease(settlementId));
    }
    @Test
    void releaseRejectsUnfinalizedCancellationEvidence() {
        cancelled();
        additionalFinalized = false;
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForRelease(settlementId));
    }
    @Test
    void completionAcceptsFinalRefundAndAdditionalPayment() {
        ready();
        additionalDue = 300000L;
        additionalPaid = 300000L;
        additionalStatus = "CONFIRMED";
        paymentReferences = List.of("additional-1");
        publish();
        assertTrue(
                adapter.verifyForCompletion(settlementId)
                        .obligationsConfirmedAndFinal());
    }
    @Test
    void completionRejectsOutstandingDebt() {
        ready();
        outstanding = 100000L;
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForCompletion(settlementId));
    }
    @Test
    void completionRejectsPendingAdditionalPayment() {
        ready();
        additionalDue = 300000L;
        additionalStatus = "PENDING";
        additionalFinalized = false;
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForCompletion(settlementId));
    }
    @Test
    void completionRejectsFalseNotRequiredClaim() {
        ready();
        additionalDue = 300000L;
        additionalStatus = "NOT_REQUIRED";
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForCompletion(settlementId));
    }
    @Test
    void missingFinalityMetadataFailsClosed() {
        refundFinalized = null;
        publish();
        assertThrows(
                FinanceEvidenceUnavailableException.class,
                () -> adapter.verifyForApply(settlementId));
    }
    @Test
    void mismatchedContractIdentityFailsClosed() {
        paymentContractId = UUID.randomUUID();
        publish();
        assertThrows(
                ContractConflictException.class,
                () -> adapter.verifyForApply(settlementId));
    }
    @Test
    void duplicateReferencesFailClosed() {
        refundReferences = List.of(
                "refund-1",
                "refund-1");
        publish();
        assertThrows(
                FinanceEvidenceUnavailableException.class,
                () -> adapter.verifyForApply(settlementId));
    }
    @Test
    void unavailablePaymentServiceFailsClosed() {
        when(gateway.billing(settlementId))
                .thenReturn(billing());
        when(gateway.payment(settlementId))
                .thenThrow(
                        new FinanceEvidenceUnavailableException(
                                "Payment unavailable"));
        assertThrows(
                FinanceEvidenceUnavailableException.class,
                () -> adapter.verifyForApply(settlementId));
    }
    @Test
    void jsonContractPreservesAllNewVerificationFields()
            throws Exception {
        cancelled();
        JsonMapper mapper =
                JsonMapper.builder().build();
        var decodedBilling = mapper.readValue(
                mapper.writeValueAsString(billing()),
                BillingSettlementVerificationResponse.class);
        var decodedPayment = mapper.readValue(
                mapper.writeValueAsString(payment()),
                PaymentSettlementVerificationResponse.class);
        assertEquals(billing(), decodedBilling);
        assertEquals(payment(), decodedPayment);
        when(gateway.billing(settlementId))
                .thenReturn(decodedBilling);
        when(gateway.payment(settlementId))
                .thenReturn(decodedPayment);
        assertTrue(
                adapter.verifyForRelease(settlementId)
                        .cancellationFenced());
    }
}
