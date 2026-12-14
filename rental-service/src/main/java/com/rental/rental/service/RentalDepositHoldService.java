package com.rental.rental.service;
import com.rental.rental.dto.DepositBalanceResponse;
import com.rental.rental.dto.DepositHoldRequest;
import com.rental.rental.dto.FinanceOperationAckResponse;
import com.rental.rental.entity.CheckoutSettlement;
import com.rental.rental.entity.ContractDeposit;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.CheckoutSettlementRepository;
import com.rental.rental.repository.ContractDepositRepository;
import com.rental.rental.repository.RentalContractRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static com.rental.rental.service.RentalFinanceOperationStore.bytes;
@Service
public class RentalDepositHoldService {
    private static final String OPERATION_TYPE = "DEPOSIT_HOLD";
    private final RentalContractRepository contracts;
    private final CheckoutSettlementRepository checkouts;
    private final ContractDepositRepository deposits;
    private final RentalDepositBalanceService balances;
    private final RentalFinanceOperationStore operations;
    private final JdbcTemplate jdbc;
    public RentalDepositHoldService(
            RentalContractRepository contracts,
            CheckoutSettlementRepository checkouts,
            ContractDepositRepository deposits,
            RentalDepositBalanceService balances,
            RentalFinanceOperationStore operations,
            JdbcTemplate jdbc) {
        this.contracts = contracts;
        this.checkouts = checkouts;
        this.deposits = deposits;
        this.balances = balances;
        this.operations = operations;
        this.jdbc = jdbc;
    }
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public FinanceOperationAckResponse hold(
            UUID contractId,
            UUID settlementId,
            DepositHoldRequest request) {
        if (request == null
                || request.expectedBalanceVersion() == null
                || request.amount() == null
                || request.receipts() == null
                || request.receipts().stream().anyMatch(
                        receipt -> receipt == null
                                || receipt.amount() == null)) {
            throw new IllegalArgumentException(
                    "Required deposit hold fields are missing");
        }
        validateRequest(contractId, settlementId, request);
        String requestHash = canonicalHash(
                contractId, settlementId, request);
        // All finance mutations must acquire this contract lock.
        RentalContract contract = contracts
                .findByIdForUpdate(contractId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Rental contract not found"));
        // Replay before checking the current status or balance version.
        var replay = operations.replay(
                request.operationId(),
                contractId,
                settlementId,
                OPERATION_TYPE,
                requestHash
        );
        if (replay.isPresent()) {
            return replay.get();
        }
        if (contract.getStatus() != ContractStatus.ACTIVE) {
            throw new ContractConflictException(
                    "Only ACTIVE contracts can hold deposits"
            );
        }
        CheckoutSettlement checkout = checkouts
                .findByContract_Id(contractId)
                .orElseThrow(() -> new ContractConflictException(
                        "Checkout handover is required"));
        if (!request.checkoutId().equals(checkout.getId())
                || checkout.getUsedRoomOnCheckoutDate() == null) {
            throw new ContractConflictException(
                    "Invalid checkout handover"
            );
        }
        Long existing = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM rental_deposit_holds
                WHERE settlement_id = ?
                """, Long.class, bytes(settlementId));
        if (existing != null && existing > 0) {
            throw new ContractConflictException(
                    "Settlement already has a deposit hold"
            );
        }
        DepositBalanceResponse balance =
                balances.getBalance(contractId);
        if (balance.balanceVersion()
                != request.expectedBalanceVersion()) {
            throw new ContractConflictException(
                    "Deposit balance version mismatch"
            );
        }
        if (request.amount() > balance.availableAmount()) {
            throw new ContractConflictException(
                    "Insufficient available deposit balance"
            );
        }
        Map<UUID, Long> remaining = new HashMap<>();
        long totalRemaining = 0L;
        for (var receipt : balance.receipts()) {
            totalRemaining = Math.addExact(
                    totalRemaining, receipt.remainingAmount());
            if (receipt.sourceReceiptId() != null) {
                remaining.put(
                        receipt.sourceReceiptId(),
                        receipt.remainingAmount()
                );
            }
        }
        if (totalRemaining != balance.availableAmount()) {
            throw new IllegalStateException(
                    "Deposit balance and receipt allocations are inconsistent"
            );
        }
        Map<UUID, ContractDeposit> sourceDeposits = new HashMap<>();
        for (ContractDeposit deposit :
                deposits.findByContract_IdOrderByCreatedAtAsc(contractId)) {
            if (deposit.getSourceReceiptId() != null) {
                sourceDeposits.put(
                        deposit.getSourceReceiptId(), deposit);
            }
        }
        for (var allocation : request.receipts()) {
            UUID sourceId = allocation.sourceReceiptId();
            if (!sourceDeposits.containsKey(sourceId)
                    || !remaining.containsKey(sourceId)) {
                throw new IllegalArgumentException(
                        "Receipt does not belong to this contract"
                );
            }
            if (allocation.amount() > remaining.get(sourceId)) {
                throw new ContractConflictException(
                        "Receipt allocation exceeds remaining amount"
                );
            }
        }
        UUID holdId = UUID.randomUUID();
        try {
            jdbc.update("""
                    INSERT INTO rental_deposit_holds
                    (id, contract_id, checkout_id,
                     settlement_id, amount, status)
                    VALUES (?, ?, ?, ?, ?, 'HELD')
                    """,
                    bytes(holdId),
                    bytes(contractId),
                    bytes(request.checkoutId()),
                    bytes(settlementId),
                    request.amount()
            );
        } catch (DuplicateKeyException ex) {
            throw new ContractConflictException(
                    "Settlement already has a deposit hold"
            );
        }
        for (var allocation : request.receipts()) {
            ContractDeposit deposit =
                    sourceDeposits.get(allocation.sourceReceiptId());
            jdbc.update("""
                    INSERT INTO rental_deposit_hold_receipts
                    (id, hold_id, deposit_id, amount)
                    VALUES (?, ?, ?, ?)
                    """,
                    bytes(UUID.randomUUID()),
                    bytes(holdId),
                    bytes(deposit.getId()),
                    allocation.amount()
            );
        }
        jdbc.update("""
                INSERT INTO rental_deposit_balances
                    (contract_id, balance_version,
                     consumed_amount, refunded_amount)
                VALUES (?, 0, 0, 0)
                ON DUPLICATE KEY UPDATE
                    contract_id = contract_id
                """, bytes(contractId));
        int updated = jdbc.update("""
                UPDATE rental_deposit_balances
                SET balance_version = balance_version + 1
                WHERE contract_id = ?
                  AND balance_version = ?
                """,
                bytes(contractId),
                request.expectedBalanceVersion()
        );
        if (updated != 1) {
            throw new ContractConflictException(
                    "Deposit balance changed concurrently"
            );
        }
        // Postcondition: both views of available deposit must agree.
        DepositBalanceResponse after =
                balances.getBalance(contractId);
        long expectedAvailable = Math.subtractExact(
                balance.availableAmount(), request.amount());
        long receiptRemaining = after.receipts().stream()
                .map(DepositBalanceResponse.ReceiptBalance::remainingAmount)
                .reduce(0L, Math::addExact);
        if (after.availableAmount() != expectedAvailable
                || receiptRemaining != expectedAvailable
                || after.balanceVersion()
                    != Math.addExact(balance.balanceVersion(), 1L)) {
            throw new IllegalStateException(
                    "Deposit hold postcondition failed"
            );
        }
        // Hold, allocations, version and ACK share one transaction.
        return operations.save(
                request.operationId(),
                contractId,
                settlementId,
                OPERATION_TYPE,
                requestHash,
                "HELD",
                request.amount()
        );
    }
    private void validateRequest(
            UUID contractId,
            UUID settlementId,
            DepositHoldRequest request) {
        if (contractId == null
                || settlementId == null
                || request == null
                || request.operationId() == null
                || request.checkoutId() == null) {
            throw new IllegalArgumentException(
                    "Contract, settlement, operation and checkout IDs are required"
            );
        }
        if (request.expectedBalanceVersion() < 0
                || request.amount() <= 0
                || request.receipts() == null
                || request.receipts().isEmpty()) {
            throw new IllegalArgumentException(
                    "Invalid deposit hold amount, version or receipts"
            );
        }
        Map<UUID, Long> unique = new HashMap<>();
        long total = 0L;
        for (var allocation : request.receipts()) {
            if (allocation == null
                    || allocation.sourceReceiptId() == null
                    || allocation.amount() <= 0) {
                throw new IllegalArgumentException(
                        "Invalid receipt allocation"
                );
            }
            if (unique.putIfAbsent(
                    allocation.sourceReceiptId(),
                    allocation.amount()) != null) {
                throw new IllegalArgumentException(
                        "Duplicate source receipt"
                );
            }
            try {
                total = Math.addExact(total, allocation.amount());
            } catch (ArithmeticException ex) {
                throw new IllegalArgumentException(
                        "Receipt allocation amount overflow"
                );
            }
        }
        if (total != request.amount()) {
            throw new IllegalArgumentException(
                    "Receipt allocations must equal hold amount"
            );
        }
    }
    private String canonicalHash(
            UUID contractId,
            UUID settlementId,
            DepositHoldRequest request) {
        List<DepositHoldRequest.ReceiptAllocation> sorted =
                request.receipts().stream()
                        .sorted(Comparator.comparing(
                                item -> item.sourceReceiptId().toString()))
                        .toList();
        StringBuilder canonical = new StringBuilder()
                .append("DEPOSIT_HOLD:v1\n")
                .append(contractId).append('\n')
                .append(settlementId).append('\n')
                .append(request.operationId()).append('\n')
                .append(request.checkoutId()).append('\n')
                .append(request.expectedBalanceVersion()).append('\n')
                .append(request.amount()).append('\n');
        for (var item : sorted) {
            canonical.append(item.sourceReceiptId())
                    .append(':')
                    .append(item.amount())
                    .append('\n');
        }
        return RentalFinanceOperationStore.hash(
                canonical.toString()
        );
    }
}
