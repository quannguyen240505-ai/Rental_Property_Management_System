package com.rental.rental.service;
import com.rental.rental.dto.FinanceCompletionRequest;
import com.rental.rental.dto.FinanceOperationAckResponse;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.CheckoutSettlementRepository;
import com.rental.rental.repository.RentalContractRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import static com.rental.rental.service.RentalFinanceOperationStore.bytes;
@Service
public class RentalFinanceCompletionService {
    private static final String TYPE = "FINANCE_COMPLETION";
    private final RentalContractRepository contracts;
    private final CheckoutSettlementRepository checkouts;
    private final RentalDepositBalanceService balances;
    private final RentalFinanceOperationStore operations;
    private final ObjectProvider<RentalFinanceCompletionEvidenceClient>
            evidenceClients;
    private final JdbcTemplate jdbc;
    public RentalFinanceCompletionService(
            RentalContractRepository contracts,
            CheckoutSettlementRepository checkouts,
            RentalDepositBalanceService balances,
            RentalFinanceOperationStore operations,
            ObjectProvider<RentalFinanceCompletionEvidenceClient>
                    evidenceClients,
            JdbcTemplate jdbc) {
        this.contracts = contracts;
        this.checkouts = checkouts;
        this.balances = balances;
        this.operations = operations;
        this.evidenceClients = evidenceClients;
        this.jdbc = jdbc;
    }
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public FinanceOperationAckResponse complete(
            UUID contractId,
            UUID settlementId,
            FinanceCompletionRequest request) {
        if (contractId == null
                || settlementId == null
                || request == null
                || request.operationId() == null
                || request.checkoutId() == null) {
            throw new IllegalArgumentException(
                    "Finance completion identities are required");
        }
        UUID operationId = request.operationId();
        UUID checkoutId = request.checkoutId();
        String requestHash = RentalFinanceOperationStore.hash(
                TYPE + ":v1\n"
                + contractId + "\n"
                + settlementId + "\n"
                + operationId + "\n"
                + checkoutId + "\n"
        );
        var contract = contracts.findByIdForUpdate(contractId)
                .orElseThrow(() ->
                        new ResourceNotFoundException(
                                "Rental contract not found"));
        var replay = operations.replay(
                operationId,
                contractId,
                settlementId,
                TYPE,
                requestHash
        );
        if (replay.isPresent()) {
            return replay.get();
        }
        require(
                contract.getStatus() == ContractStatus.ACTIVE,
                "Only ACTIVE contracts can complete finance"
        );
        var checkout = checkouts.findByContract_Id(contractId)
                .orElseThrow(() ->
                        new ContractConflictException(
                                "Checkout handover is missing"));
        require(
                checkoutId.equals(checkout.getId())
                        && checkout.getCheckoutDate() != null
                        && checkout.getUsedRoomOnCheckoutDate() != null
                        && checkout.getCreatedAt() != null,
                "Checkout handover identity is invalid"
        );
        require(
                contract.getStartDate() != null && contract.getEndDate() != null,
                "Checkout is outside the eligible contract period"
        );
        LocalDate effectiveEnd = CheckoutBillingCutoff.effectiveEnd(
                checkout.getCheckoutDate(),
                checkout.getUsedRoomOnCheckoutDate(),
                contract.getEndDate()
        );
        require(
                effectiveEnd.isAfter(contract.getStartDate()),
                "Checkout is outside the eligible contract period"
        );
        LocalDate todayInVietnam = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        require(
                !checkout.getCheckoutDate().isAfter(todayInVietnam),
                "Checkout date cannot be in the future"
        );
        require(
                !effectiveEnd.isAfter(todayInVietnam),
                "Checkout billing cutoff has not been reached"
        );
        var balance = balances.getBalance(contractId);
        require(
                balance.heldAmount() == 0L
                        && balance.availableAmount() == 0L,
                "Deposit settlement is not fully resolved"
        );
        require(
                balance.receipts().stream().allMatch(
                        receipt -> receipt.remainingAmount() == 0L),
                "Unresolved deposit receipt allocations"
        );
        require(
                Math.addExact(
                        balance.consumedAmount(),
                        balance.refundedAmount())
                        == balance.totalAppliedAmount(),
                "Deposit balance is inconsistent"
        );
        var client = evidenceClients.getIfAvailable();
        if (client == null) {
            throw new FinanceEvidenceUnavailableException(
                    "Trusted completion verification is not configured");
        }
        var evidence = client.verifyForCompletion(settlementId);
        if (evidence == null
                || evidence.billing() == null
                || evidence.payment() == null) {
            throw new FinanceEvidenceUnavailableException(
                    "Incomplete finance completion evidence");
        }
        var billing = evidence.billing();
        var payment = evidence.payment();
        require(
                contractId.equals(billing.contractId())
                        && contractId.equals(payment.contractId())
                        && checkoutId.equals(billing.checkoutId())
                        && checkoutId.equals(payment.checkoutId())
                        && settlementId.equals(billing.settlementId())
                        && settlementId.equals(payment.settlementId()),
                "Finance completion evidence identity mismatch"
        );
        require(
                "READY_FOR_COMPLETION".equals(
                        billing.settlementStatus()),
                "Billing settlement is not READY_FOR_COMPLETION"
        );
        require(
                billing.financeCompletedAt() == null,
                "Billing already records finance completion"
        );
        require(
                evidence.obligationsConfirmedAndFinal(),
                "Financial obligations are not confirmed and final"
        );
        if (payment.verifiedAt() == null
                || payment.refundStatus() == null
                || payment.additionalPaymentStatus() == null) {
            throw new FinanceEvidenceUnavailableException(
                    "Payment verification metadata is missing");
        }
        long debt = money(billing.debtOffsetAmount());
        long deduction = money(billing.deductionOffsetAmount());
        long refundDue = money(billing.refundDueAmount());
        long additionalDue = money(billing.additionalDueAmount());
        long outstanding = money(billing.outstandingAmount());
        long refundPaid = money(payment.refundPaidAmount());
        long additionalPaid = money(payment.additionalPaidAmount());
        require(outstanding == 0L, "Outstanding debt is not zero");
        require(
                refundDue == refundPaid,
                "Refund obligation is not fully paid"
        );
        require(
                additionalDue == additionalPaid,
                "Additional payment is not fully collected"
        );
        long consumed = Math.addExact(debt, deduction);
        if (consumed > 0L) {
            requireReferences(billing.billingLedgerReferences());
        }
        if (refundPaid > 0L) {
            requireReferences(payment.refundEvidenceReferences());
        }
        if (additionalPaid > 0L) {
            requireReferences(payment.paymentEvidenceReferences());
        }
        require(
                balance.consumedAmount() == consumed
                        && balance.refundedAmount() == refundPaid,
                "Finance amounts do not match local deposit accounting"
        );
        if (balance.totalAppliedAmount() > 0L) {
            require(
                    billing.depositApplyAckId() != null,
                    "Deposit Apply ACK is required"
            );
            verifyApplyAck(
                    contractId,
                    checkoutId,
                    settlementId,
                    billing.depositApplyAckId(),
                    balance.totalAppliedAmount()
            );
        } else {
            require(
                    billing.depositApplyAckId() == null
                            && consumed == 0L
                            && refundPaid == 0L,
                    "Unexpected deposit evidence for zero-deposit contract"
            );
            Long appliedHoldCount = jdbc.queryForObject("""
                    SELECT COUNT(*)
                    FROM rental_deposit_holds
                    WHERE contract_id = ?
                      AND status IN ('HELD', 'APPLIED')
                    """, Long.class, bytes(contractId));
            require(
                    appliedHoldCount != null
                            && appliedHoldCount == 0L,
                    "Unexpected deposit hold"
            );
        }
        Long existingCompletion = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM rental_finance_completions
                WHERE contract_id = ?
                   OR settlement_id = ?
                """,
                Long.class,
                bytes(contractId),
                bytes(settlementId)
        );
        require(
                existingCompletion != null
                        && existingCompletion == 0L,
                "Finance completion already exists"
        );
        contract.setStatus(ContractStatus.ENDED);
        contracts.saveAndFlush(contract);
        var ack = operations.save(
                operationId,
                contractId,
                settlementId,
                TYPE,
                requestHash,
                "COMPLETED",
                null
        );
        jdbc.update("""
                INSERT INTO rental_finance_completions
                    (id, contract_id, checkout_id, settlement_id,
                     operation_id, completed_at)
                VALUES (?, ?, ?, ?, ?, UTC_TIMESTAMP(6))
                """,
                bytes(UUID.randomUUID()),
                bytes(contractId),
                bytes(checkoutId),
                bytes(settlementId),
                bytes(operationId)
        );
        /*
         * Do not dispatch until Checkpoint E binds this intent
         * to a verified Property occupancy identity.
         */
        jdbc.update("""
                INSERT INTO rental_property_release_intents
                    (operation_id, contract_id, room_id,
                     finance_operation_id, status)
                VALUES (?, ?, ?, ?,
                        'AWAITING_OCCUPANCY_IDENTITY')
                """,
                bytes(UUID.randomUUID()),
                bytes(contractId),
                bytes(contract.getRoomId()),
                bytes(operationId)
        );
        return ack;
    }
    private void verifyApplyAck(
            UUID contractId,
            UUID checkoutId,
            UUID settlementId,
            UUID ackId,
            long amount) {
        Long matched = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM rental_finance_operations o
                JOIN rental_deposit_holds h
                  ON h.contract_id = o.contract_id
                 AND h.settlement_id = o.settlement_id
                WHERE o.contract_id = ?
                  AND o.settlement_id = ?
                  AND o.ack_id = ?
                  AND o.operation_type = 'DEPOSIT_APPLY'
                  AND h.checkout_id = ?
                  AND h.status = 'APPLIED'
                  AND h.amount = ?
                  AND JSON_UNQUOTE(
                        JSON_EXTRACT(o.ack_payload, '$.status')
                      ) = 'APPLIED'
                  AND JSON_UNQUOTE(
                        JSON_EXTRACT(o.ack_payload, '$.amount')
                      ) = ?
                """,
                Long.class,
                bytes(contractId),
                bytes(settlementId),
                bytes(ackId),
                bytes(checkoutId),
                amount,
                Long.toString(amount)
        );
        require(
                matched != null && matched == 1L,
                "Deposit Apply ACK is not valid for this settlement"
        );
    }
    private static long money(Long value) {
        if (value == null || value < 0L) {
            throw new FinanceEvidenceUnavailableException(
                    "Invalid financial verification amount");
        }
        return value;
    }
    private static void requireReferences(List<String> refs) {
        require(
                refs != null
                        && !refs.isEmpty()
                        && refs.stream().allMatch(
                                ref -> ref != null && !ref.isBlank())
                        && new HashSet<>(refs).size() == refs.size(),
                "Invalid financial evidence references"
        );
    }
    private static void require(
            boolean condition, String message) {
        if (!condition) {
            throw new ContractConflictException(message);
        }
    }
}
