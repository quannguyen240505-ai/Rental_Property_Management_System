package com.rental.rental.integration;
import com.rental.rental.dto.BillingSettlementVerificationResponse;
import com.rental.rental.dto.PaymentSettlementVerificationResponse;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import com.rental.rental.service.RentalFinanceEvidenceClient;
import com.rental.rental.service.RentalFinanceCompletionEvidenceClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
@Component
@ConditionalOnProperty(
        name = "rental.outbound.finance-enabled",
        havingValue = "true")
public class TrustedRentalFinanceEvidenceAdapter
        implements RentalFinanceEvidenceClient,
                   RentalFinanceCompletionEvidenceClient {
    private static final Set<String> PAYMENT_STATUSES = Set.of(
            "NOT_REQUIRED",
            "PENDING",
            "CONFIRMED",
            "CANCELLED");
    private final HttpFinanceVerificationGateway gateway;
    public TrustedRentalFinanceEvidenceAdapter(
            HttpFinanceVerificationGateway gateway) {
        this.gateway = gateway;
    }
    @Override
    public VerifiedEvidence verifyForApply(UUID settlementId) {
        Evidence evidence = load(settlementId);
        var b = evidence.billing();
        var p = evidence.payment();
        require(
                "PROCESSING".equals(b.settlementStatus()),
                "Billing settlement is not PROCESSING");
        requireUnfenced(evidence);
        require(
                b.financeCompletedAt() == null
                        && b.depositApplyAckId() == null,
                "Settlement already references a completed operation");
        require(
                Boolean.FALSE.equals(b.releaseAllowed()),
                "Settlement cannot apply and release simultaneously");
        requireNoPendingOperations(evidence);
        requireFinalizedLedger(b);
        requireFinalizedObligation(
                b.refundDueAmount(),
                p.refundPaidAmount(),
                p.refundStatus(),
                p.refundEvidenceReferences(),
                p.refundEvidenceFinalized(),
                "Refund");
        /*
         * Additional payment may be unresolved during Apply.
         * It must nevertheless contain valid metadata.
         * Finance Completion requires full finality.
         */
        validateAdditionalDuringApply(b, p);
        return new VerifiedEvidence(
                b,
                p,
                true,
                false,
                false);
    }
    @Override
    public VerifiedEvidence verifyForRelease(UUID settlementId) {
        Evidence evidence = load(settlementId);
        var b = evidence.billing();
        var p = evidence.payment();
        require(
                "CANCELLED".equals(b.settlementStatus())
                        && Boolean.TRUE.equals(b.releaseAllowed()),
                "Billing has not authorized cancellation release");
        require(
                Boolean.TRUE.equals(b.cancellationFenced())
                        && Boolean.TRUE.equals(p.cancellationFenced())
                        && b.cancellationFenceId() != null
                        && b.cancellationFenceId().equals(
                                p.cancellationFenceId()),
                "Coordinated cancellation fence is invalid");
        requireNoPendingOperations(evidence);
        require(
                Boolean.TRUE.equals(b.ledgerFinalized())
                        && Boolean.TRUE.equals(
                                p.refundEvidenceFinalized())
                        && Boolean.TRUE.equals(
                                p.additionalPaymentEvidenceFinalized()),
                "Cancellation evidence is not finalized");
        require(
                b.debtOffsetAmount() == 0L
                        && b.deductionOffsetAmount() == 0L
                        && p.refundPaidAmount() == 0L
                        && p.additionalPaidAmount() == 0L
                        && b.depositApplyAckId() == null
                        && b.financeCompletedAt() == null,
                "Settlement has irreversible financial activity");
        require(
                b.billingLedgerReferences().isEmpty()
                        && p.refundEvidenceReferences().isEmpty()
                        && p.paymentEvidenceReferences().isEmpty(),
                "Financial evidence prevents release");
        requireCancelledObligation(
                b.refundDueAmount(),
                p.refundStatus());
        requireCancelledObligation(
                b.additionalDueAmount(),
                p.additionalPaymentStatus());
        return new VerifiedEvidence(
                b,
                p,
                false,
                true,
                true);
    }
    @Override
    public VerifiedCompletion verifyForCompletion(
            UUID settlementId) {
        Evidence evidence = load(settlementId);
        var b = evidence.billing();
        var p = evidence.payment();
        require(
                "READY_FOR_COMPLETION".equals(
                        b.settlementStatus()),
                "Billing settlement is not READY_FOR_COMPLETION");
        requireUnfenced(evidence);
        requireNoPendingOperations(evidence);
        require(
                Boolean.FALSE.equals(b.releaseAllowed())
                        && b.financeCompletedAt() == null,
                "Settlement has conflicting completion metadata");
        require(
                b.outstandingAmount() == 0L,
                "Outstanding debt remains");
        requireFinalizedLedger(b);
        requireFinalizedObligation(
                b.refundDueAmount(),
                p.refundPaidAmount(),
                p.refundStatus(),
                p.refundEvidenceReferences(),
                p.refundEvidenceFinalized(),
                "Refund");
        requireFinalizedObligation(
                b.additionalDueAmount(),
                p.additionalPaidAmount(),
                p.additionalPaymentStatus(),
                p.paymentEvidenceReferences(),
                p.additionalPaymentEvidenceFinalized(),
                "Additional payment");
        return new VerifiedCompletion(
                b,
                p,
                true);
    }
    private Evidence load(UUID settlementId) {
        if (settlementId == null) {
            throw new IllegalArgumentException(
                    "Settlement ID is required");
        }
        var billing = gateway.billing(settlementId);
        var payment = gateway.payment(settlementId);
        if (billing == null || payment == null) {
            throw unavailable(
                    "Finance verification response is missing");
        }
        validateMetadata(
                settlementId,
                billing,
                payment);
        return new Evidence(billing, payment);
    }
    private static void validateMetadata(
            UUID settlementId,
            BillingSettlementVerificationResponse b,
            PaymentSettlementVerificationResponse p) {
        if (b.settlementId() == null
                || p.settlementId() == null
                || b.contractId() == null
                || p.contractId() == null
                || b.checkoutId() == null
                || p.checkoutId() == null) {
            throw unavailable(
                    "Finance verification identity is missing");
        }
        require(
                settlementId.equals(b.settlementId())
                        && settlementId.equals(p.settlementId())
                        && b.contractId().equals(p.contractId())
                        && b.checkoutId().equals(p.checkoutId()),
                "Billing and Payment verification identities differ");
        if (b.settlementStatus() == null
                || b.settlementStatus().isBlank()
                || b.releaseAllowed() == null
                || b.cancellationFenced() == null
                || b.pendingFinancialOperations() == null
                || b.ledgerFinalized() == null
                || p.cancellationFenced() == null
                || p.pendingFinancialOperations() == null
                || p.refundEvidenceFinalized() == null
                || p.additionalPaymentEvidenceFinalized() == null
                || p.verifiedAt() == null
                || p.refundStatus() == null
                || p.additionalPaymentStatus() == null) {
            throw unavailable(
                    "Required verification metadata is missing");
        }
        if (!PAYMENT_STATUSES.contains(p.refundStatus())
                || !PAYMENT_STATUSES.contains(
                        p.additionalPaymentStatus())) {
            throw unavailable(
                    "Unknown Payment verification status");
        }
        money(b.debtOffsetAmount());
        money(b.deductionOffsetAmount());
        money(b.refundDueAmount());
        money(b.additionalDueAmount());
        money(b.outstandingAmount());
        money(p.refundPaidAmount());
        money(p.additionalPaidAmount());
        validateReferences(b.billingLedgerReferences());
        validateReferences(p.refundEvidenceReferences());
        validateReferences(p.paymentEvidenceReferences());
        require(
                Collections.disjoint(
                        p.refundEvidenceReferences(),
                        p.paymentEvidenceReferences()),
                "Payment evidence is reused across obligations");
        try {
            Math.addExact(
                    Math.addExact(
                            b.debtOffsetAmount(),
                            b.deductionOffsetAmount()),
                    p.refundPaidAmount());
        } catch (ArithmeticException ex) {
            throw unavailable(
                    "Finance verification amount overflow");
        }
        validateFenceMetadata(
                b.cancellationFenced(),
                b.cancellationFenceId());
        validateFenceMetadata(
                p.cancellationFenced(),
                p.cancellationFenceId());
    }
    private static void validateFenceMetadata(
            Boolean fenced,
            UUID fenceId) {
        if (Boolean.TRUE.equals(fenced)
                != (fenceId != null)) {
            throw unavailable(
                    "Inconsistent cancellation fence metadata");
        }
    }
    private static void requireUnfenced(
            Evidence evidence) {
        require(
                Boolean.FALSE.equals(
                        evidence.billing().cancellationFenced())
                        && Boolean.FALSE.equals(
                                evidence.payment().cancellationFenced()),
                "Settlement is cancellation-fenced");
    }
    private static void requireNoPendingOperations(
            Evidence evidence) {
        require(
                Boolean.FALSE.equals(
                        evidence.billing()
                                .pendingFinancialOperations())
                        && Boolean.FALSE.equals(
                                evidence.payment()
                                        .pendingFinancialOperations()),
                "Financial operations are still pending");
    }
    private static void requireFinalizedLedger(
            BillingSettlementVerificationResponse b) {
        require(
                Boolean.TRUE.equals(b.ledgerFinalized()),
                "Billing ledger is not finalized");
        long consumed = Math.addExact(
                b.debtOffsetAmount(),
                b.deductionOffsetAmount());
        if (consumed > 0L) {
            require(
                    !b.billingLedgerReferences().isEmpty(),
                    "Confirmed offsets require ledger references");
        }
    }
    private static void requireFinalizedObligation(
            long due,
            long paid,
            String status,
            List<String> references,
            Boolean finalized,
            String obligation) {
        require(
                Boolean.TRUE.equals(finalized),
                obligation + " evidence is not finalized");
        require(
                due == paid,
                obligation + " amount does not match");
        if (due == 0L) {
            require(
                    "NOT_REQUIRED".equals(status)
                            && references.isEmpty(),
                    obligation + " is not confirmed as unnecessary");
        } else {
            require(
                    "CONFIRMED".equals(status)
                            && !references.isEmpty(),
                    obligation + " is not fully confirmed");
        }
    }
    private static void validateAdditionalDuringApply(
            BillingSettlementVerificationResponse b,
            PaymentSettlementVerificationResponse p) {
        require(
                p.additionalPaidAmount()
                        <= b.additionalDueAmount(),
                "Additional payment exceeds obligation");
        switch (p.additionalPaymentStatus()) {
            case "NOT_REQUIRED" -> requireFinalizedObligation(
                    b.additionalDueAmount(),
                    p.additionalPaidAmount(),
                    p.additionalPaymentStatus(),
                    p.paymentEvidenceReferences(),
                    p.additionalPaymentEvidenceFinalized(),
                    "Additional payment");
            case "CONFIRMED" -> requireFinalizedObligation(
                    b.additionalDueAmount(),
                    p.additionalPaidAmount(),
                    p.additionalPaymentStatus(),
                    p.paymentEvidenceReferences(),
                    p.additionalPaymentEvidenceFinalized(),
                    "Additional payment");
            case "PENDING" -> require(
                    b.additionalDueAmount() > 0L
                            && Boolean.FALSE.equals(
                                p.additionalPaymentEvidenceFinalized()),
                    "Pending additional payment is inconsistent");
            default -> throw new ContractConflictException(
                    "Additional payment was cancelled");
        }
    }
    private static void requireCancelledObligation(
            long due,
            String status) {
        require(
                "CANCELLED".equals(status)
                        || (due == 0L
                            && "NOT_REQUIRED".equals(status)),
                "Payment obligation is not safely cancelled");
    }
    private static void validateReferences(
            List<String> references) {
        if (references == null
                || references.stream().anyMatch(
                        value -> value == null
                                || value.isBlank())
                || new HashSet<>(references).size()
                        != references.size()) {
            throw unavailable(
                    "Invalid finance verification references");
        }
    }
    private static long money(Long amount) {
        if (amount == null || amount < 0L) {
            throw unavailable(
                    "Invalid finance verification amount");
        }
        return amount;
    }
    private static void require(
            boolean condition,
            String message) {
        if (!condition) {
            throw new ContractConflictException(message);
        }
    }
    private static FinanceEvidenceUnavailableException unavailable(
            String message) {
        return new FinanceEvidenceUnavailableException(message);
    }
    private record Evidence(
            BillingSettlementVerificationResponse billing,
            PaymentSettlementVerificationResponse payment
    ) {}
}
