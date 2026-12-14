package com.rental.rental.service;
import com.rental.rental.dto.*;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.RentalContractRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import static com.rental.rental.service.RentalFinanceOperationStore.bytes;
@Service
public class RentalDepositSettlementService {
    private static final String APPLY = "DEPOSIT_APPLY";
    private static final String RELEASE = "DEPOSIT_RELEASE";
    private final RentalContractRepository contracts;
    private final RentalDepositBalanceService balances;
    private final RentalFinanceOperationStore operations;
    private final ObjectProvider<RentalFinanceEvidenceClient> evidenceClients;
    private final JdbcTemplate jdbc;
    public RentalDepositSettlementService(
            RentalContractRepository contracts,
            RentalDepositBalanceService balances,
            RentalFinanceOperationStore operations,
            ObjectProvider<RentalFinanceEvidenceClient> evidenceClients,
            JdbcTemplate jdbc) {
        this.contracts = contracts;
        this.balances = balances;
        this.operations = operations;
        this.evidenceClients = evidenceClients;
        this.jdbc = jdbc;
    }
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public FinanceOperationAckResponse apply(
            UUID contractId,
            UUID settlementId,
            DepositApplyRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Apply request is required");
        }
        return transition(
                contractId,
                settlementId,
                request.operationId(),
                request.checkoutId(),
                request.expectedBalanceVersion(),
                APPLY,
                request
        );
    }
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public FinanceOperationAckResponse release(
            UUID contractId,
            UUID settlementId,
            DepositReleaseRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Release request is required");
        }
        return transition(
                contractId,
                settlementId,
                request.operationId(),
                request.checkoutId(),
                request.expectedBalanceVersion(),
                RELEASE,
                null
        );
    }
    private FinanceOperationAckResponse transition(
            UUID contractId,
            UUID settlementId,
            UUID operationId,
            UUID checkoutId,
            Long expectedVersion,
            String operationType,
            DepositApplyRequest applyRequest) {
        if (contractId == null
                || settlementId == null
                || operationId == null
                || checkoutId == null
                || expectedVersion == null
                || expectedVersion < 0) {
            throw new IllegalArgumentException(
                    "IDs and non-negative balance version are required");
        }
        boolean applying = APPLY.equals(operationType);
        String canonical =
                operationType
                + (applying ? ":v2\n" : ":v1\n")
                + contractId + "\n"
                + settlementId + "\n"
                + operationId + "\n"
                + checkoutId + "\n"
                + expectedVersion + "\n";
        if (applying) {
            validateApplyRequest(applyRequest);
            canonical +=
                    applyRequest.debtOffsetAmount() + "\n"
                    + applyRequest.deductionOffsetAmount() + "\n"
                    + applyRequest.refundPaidAmount() + "\n"
                    + canonicalReferences(
                            applyRequest.billingLedgerReferences())
                    + canonicalReferences(
                            applyRequest.paymentEvidenceReferences());
        }
        String requestHash =
                RentalFinanceOperationStore.hash(canonical);
        var contract = contracts.findByIdForUpdate(contractId)
                .orElseThrow(() ->
                        new ResourceNotFoundException(
                                "Rental contract not found"));
        // Retry must not require another upstream request.
        var replay = operations.replay(
                operationId, contractId, settlementId,
                operationType, requestHash);
        if (replay.isPresent()) {
            return replay.get();
        }
        require(
                contract.getStatus() == ContractStatus.ACTIVE,
                "Only ACTIVE contracts can settle deposits"
        );
        HoldRow hold = findHold(contractId, checkoutId, settlementId);
        require(
                "HELD".equals(hold.status()),
                "Deposit hold is no longer HELD"
        );
        var before = balances.getBalance(contractId);
        require(
                before.balanceVersion() == expectedVersion,
                "Deposit balance version mismatch"
        );
        require(
                hold.amount() > 0
                        && before.heldAmount() >= hold.amount(),
                "Invalid held deposit balance"
        );
        assertConsistentBalance(before);
        RentalFinanceEvidenceClient client =
                evidenceClients.getIfAvailable();
        if (client == null) {
            throw new FinanceEvidenceUnavailableException(
                    "Trusted finance verification is not configured");
        }
        var evidence = applying
                ? client.verifyForApply(settlementId)
                : client.verifyForRelease(settlementId);
        validateIdentity(
                evidence, contractId, checkoutId, settlementId);
        var billing = evidence.billing();
        var payment = evidence.payment();
        long debt = nonNegative(billing.debtOffsetAmount());
        long deduction = nonNegative(billing.deductionOffsetAmount());
        long refundDue = nonNegative(billing.refundDueAmount());
        long refundPaid = nonNegative(payment.refundPaidAmount());
        long additionalPaid = nonNegative(payment.additionalPaidAmount());
        nonNegative(billing.additionalDueAmount());
        nonNegative(billing.outstandingAmount());
        long consumedDelta = 0L;
        long refundedDelta = 0L;
        String targetStatus;
        if (applying) {
            require(
                    applyRequest.debtOffsetAmount() == debt
                            && applyRequest.deductionOffsetAmount()
                                    == deduction
                            && applyRequest.refundPaidAmount()
                                    == refundPaid,
                    "Apply request amounts do not match verified finance"
            );
            require(
                    canonicalReferences(
                            applyRequest.billingLedgerReferences())
                    .equals(canonicalReferences(
                            billing.billingLedgerReferences())),
                    "Billing ledger references do not match"
            );
            require(
                    canonicalReferences(
                            applyRequest.paymentEvidenceReferences())
                    .equals(canonicalReferences(
                            payment.refundEvidenceReferences())),
                    "Payment refund evidence references do not match"
            );
            require(
                    "PROCESSING".equals(billing.settlementStatus()),
                    "Settlement is not eligible for deposit apply"
            );
            require(
                    evidence.confirmedOffsetsAndRefund(),
                    "Financial evidence is not confirmed"
            );
            require(
                    refundPaid == refundDue,
                    "Actual refund does not match refund obligation"
            );
            consumedDelta = Math.addExact(debt, deduction);
            refundedDelta = refundPaid;
            require(
                    Math.addExact(consumedDelta, refundedDelta)
                            == hold.amount(),
                    "Confirmed financial amounts must equal held amount"
            );
            if (consumedDelta > 0) {
                requireReferences(billing.billingLedgerReferences());
            }
            if (refundedDelta > 0) {
                requireReferences(payment.refundEvidenceReferences());
            }
            require(
                    billing.depositApplyAckId() == null,
                    "Billing already references another deposit apply ACK"
            );
            targetStatus = "APPLIED";
        } else {
            require(
                    "CANCELLED".equals(billing.settlementStatus())
                            && Boolean.TRUE.equals(
                                    billing.releaseAllowed()),
                    "Billing does not authorize deposit release"
            );
            require(
                    evidence.cancellationFenced()
                            && evidence.noFinancialImpactOrPendingOperations(),
                    "Cancellation is not final or has financial activity"
            );
            require(
                    debt == 0L
                            && deduction == 0L
                            && refundPaid == 0L
                            && additionalPaid == 0L
                            && billing.depositApplyAckId() == null,
                    "Settlement has financial impact"
            );
            requireEmptyReferences(
                    billing.billingLedgerReferences());
            requireEmptyReferences(
                    payment.refundEvidenceReferences());
            requireEmptyReferences(
                    payment.paymentEvidenceReferences());
            targetStatus = "RELEASED";
        }
        int changedHold = jdbc.update("""
                UPDATE rental_deposit_holds
                SET status = ?
                WHERE id = ?
                  AND contract_id = ?
                  AND status = 'HELD'
                """,
                targetStatus,
                hold.id(),
                bytes(contractId)
        );
        require(
                changedHold == 1,
                "Deposit hold changed concurrently"
        );
        int changedBalance = jdbc.update("""
                UPDATE rental_deposit_balances
                SET balance_version = balance_version + 1,
                    consumed_amount = consumed_amount + ?,
                    refunded_amount = refunded_amount + ?
                WHERE contract_id = ?
                  AND balance_version = ?
                """,
                consumedDelta,
                refundedDelta,
                bytes(contractId),
                expectedVersion
        );
        require(
                changedBalance == 1,
                "Deposit balance changed concurrently"
        );
        var after = balances.getBalance(contractId);
        assertConsistentBalance(after);
        long expectedAvailable = applying
                ? before.availableAmount()
                : Math.addExact(
                        before.availableAmount(), hold.amount());
        if (after.balanceVersion()
                    != Math.addExact(expectedVersion, 1L)
                || after.availableAmount() != expectedAvailable
                || after.heldAmount()
                    != Math.subtractExact(
                            before.heldAmount(), hold.amount())
                || after.consumedAmount()
                    != Math.addExact(
                            before.consumedAmount(), consumedDelta)
                || after.refundedAmount()
                    != Math.addExact(
                            before.refundedAmount(), refundedDelta)) {
            throw new IllegalStateException(
                    "Deposit settlement postcondition failed");
        }
        return operations.save(
                operationId,
                contractId,
                settlementId,
                operationType,
                requestHash,
                targetStatus,
                hold.amount()
        );
    }
    private static void validateApplyRequest(
            DepositApplyRequest request) {
        if (request == null
                || request.debtOffsetAmount() == null
                || request.deductionOffsetAmount() == null
                || request.refundPaidAmount() == null
                || request.debtOffsetAmount() < 0L
                || request.deductionOffsetAmount() < 0L
                || request.refundPaidAmount() < 0L) {
            throw new IllegalArgumentException(
                    "Apply financial amounts must be non-negative");
        }
        canonicalReferences(
                request.billingLedgerReferences());
        canonicalReferences(
                request.paymentEvidenceReferences());
        try {
            long consumed = Math.addExact(
                    request.debtOffsetAmount(),
                    request.deductionOffsetAmount());
            Math.addExact(
                    consumed,
                    request.refundPaidAmount());
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException(
                    "Apply financial amount overflow");
        }
    }
    /*
     * Evidence references are treated as unordered sets.
     * Length-prefix encoding avoids delimiter ambiguity.
     */
    private static String canonicalReferences(
            List<String> references) {
        if (references == null
                || references.stream().anyMatch(
                        ref -> ref == null || ref.isBlank())
                || new HashSet<>(references).size()
                        != references.size()) {
            throw new IllegalArgumentException(
                    "Invalid financial evidence references");
        }
        var canonical = new StringBuilder();
        canonical.append(references.size()).append('\n');
        for (String reference :
                references.stream().sorted().toList()) {
            canonical.append(reference.length())
                    .append(':')
                    .append(reference)
                    .append('\n');
        }
        return canonical.toString();
    }
    private HoldRow findHold(
            UUID contractId,
            UUID checkoutId,
            UUID settlementId) {
        return jdbc.query("""
                SELECT id, amount, status
                FROM rental_deposit_holds
                WHERE contract_id = ?
                  AND checkout_id = ?
                  AND settlement_id = ?
                """,
                (rs, rowNum) -> new HoldRow(
                        rs.getBytes("id"),
                        rs.getLong("amount"),
                        rs.getString("status")
                ),
                bytes(contractId),
                bytes(checkoutId),
                bytes(settlementId)
        ).stream().findFirst().orElseThrow(() ->
                new ResourceNotFoundException(
                        "Deposit hold not found"));
    }
    private void validateIdentity(
            RentalFinanceEvidenceClient.VerifiedEvidence evidence,
            UUID contractId,
            UUID checkoutId,
            UUID settlementId) {
        if (evidence == null
                || evidence.billing() == null
                || evidence.payment() == null) {
            throw new FinanceEvidenceUnavailableException(
                    "Incomplete finance verification response");
        }
        var b = evidence.billing();
        var p = evidence.payment();
        require(
                contractId.equals(b.contractId())
                        && contractId.equals(p.contractId())
                        && checkoutId.equals(b.checkoutId())
                        && checkoutId.equals(p.checkoutId())
                        && settlementId.equals(b.settlementId())
                        && settlementId.equals(p.settlementId()),
                "Finance evidence identity mismatch"
        );
        if (b.settlementStatus() == null
                || p.refundStatus() == null
                || p.additionalPaymentStatus() == null
                || p.verifiedAt() == null) {
            throw new FinanceEvidenceUnavailableException(
                    "Finance verification metadata is missing");
        }
    }
    private static long nonNegative(Long value) {
        if (value == null || value < 0) {
            throw new FinanceEvidenceUnavailableException(
                    "Invalid financial amount in verification response");
        }
        return value;
    }
    private static void requireReferences(List<String> references) {
        require(
                references != null
                        && !references.isEmpty()
                        && references.stream().allMatch(
                                item -> item != null && !item.isBlank())
                        && new HashSet<>(references).size()
                                == references.size(),
                "Missing or duplicate financial evidence references"
        );
    }
    private static void requireEmptyReferences(
            List<String> references) {
        require(
                references != null && references.isEmpty(),
                "Financial evidence prevents release"
        );
    }
    private static void assertConsistentBalance(
            DepositBalanceResponse balance) {
        long remaining = balance.receipts().stream()
                .map(DepositBalanceResponse.ReceiptBalance::remainingAmount)
                .reduce(0L, Math::addExact);
        if (remaining != balance.availableAmount()) {
            throw new IllegalStateException(
                    "Receipt allocations and balance are inconsistent");
        }
    }
    private static void require(
            boolean condition, String message) {
        if (!condition) {
            throw new ContractConflictException(message);
        }
    }
    private record HoldRow(
            byte[] id,
            long amount,
            String status
    ) {}
}
