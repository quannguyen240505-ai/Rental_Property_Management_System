package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.DepositSummaryResponse;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.ContractDepositRepository;
import com.rental.rental.repository.RentalContractRepository;

import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ApplyContractDepositService {
    private final RentalContractRepository contracts;
    private final ContractDepositRepository deposits;
    private final RentalContractAccessService access;
    private final PaymentReceiptClient payment;
    private final RoomActivationLockManager locks;
    private final TransactionTemplate transactions;

    public ApplyContractDepositService(
            RentalContractRepository contracts, ContractDepositRepository deposits,
            RentalContractAccessService access, PaymentReceiptClient payment,
            RoomActivationLockManager locks, PlatformTransactionManager transactionManager
    ) {
        this.contracts = contracts;
        this.deposits = deposits;
        this.access = access;
        this.payment = payment;
        this.locks = locks;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public DepositSummaryResponse apply(UUID contractId, UUID receiptId) {
        return applyVerified(contractId, payment.verify(receiptId));
    }

    public DepositSummaryResponse applyTopup(UUID contractId, UUID receiptId) {
        // Payment reads Rental's contract context while verifying a top-up.
        return applyVerified(contractId, payment.verifyTopup(contractId, receiptId));
    }

    private DepositSummaryResponse applyVerified(UUID contractId, PaymentReceiptClient.Receipt receipt) {
        return transactions.execute(status -> {
            var contract = contracts.findByIdForUpdate(contractId)
                    .orElseThrow(() -> new ResourceNotFoundException("Rental contract not found"));
            access.requireContractAccess(contract);
            locks.lockRoom(contract.getRoomId());

            if (!contract.getRoomId().equals(receipt.roomId())
                    || !receipt.customerId().equals(contract.getTenantProfile().getUserId())
                    || !Objects.equals(contract.getHoldId(), receipt.holdId())
                    || !Boolean.TRUE.equals(receipt.verified())
                    || !"OWNER_VERIFIED".equals(receipt.status())) {
                throw new ContractConflictException("Receipt is unverified or does not match the rental contract");
            }

            var existing = deposits.findBySourceReceiptId(receipt.receiptId());
            if (existing.isPresent() && (!contractId.equals(existing.get().getContract().getId())
                    || !receipt.amount().equals(existing.get().getAppliedAmount()))) {
                throw new ContractConflictException("Receipt has already been applied with different details");
            }

            long applied = deposits.sumAppliedAmountByContractId(contractId);
            long required = contract.getDepositRequired();
            if (applied < 0 || applied > required) {
                throw new ContractConflictException("Invalid contract deposit balance");
            }
            if (existing.isEmpty()) {
                if (contract.getStatus() != ContractStatus.DRAFT || !Boolean.TRUE.equals(receipt.eligible())) {
                    throw new ContractConflictException("DRAFT contract and eligible receipt required");
                }
                if (receipt.amount() > required - applied) {
                    throw new ContractConflictException("Receipt exceeds remaining deposit");
                }
                DepositApplicationService.recordReceipt(
                        deposits, contract, contractId, receipt.receiptId(), receipt.amount());
                applied += receipt.amount();
            }
            return new DepositSummaryResponse(contractId, required, applied, required - applied);
        });
    }
}
