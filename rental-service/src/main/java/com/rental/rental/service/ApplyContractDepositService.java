package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.DepositSummaryResponse;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.ContractDepositRepository;
import com.rental.rental.repository.RentalContractRepository;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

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
        return applyReceipt(contractId, () -> payment.verify(receiptId));
    }

    public DepositSummaryResponse applyTopup(UUID contractId, UUID receiptId) {
        return applyReceipt(contractId, () -> payment.verifyTopup(contractId, receiptId));
    }

    private DepositSummaryResponse applyReceipt(UUID contractId, Supplier<PaymentReceiptClient.Receipt> verify) {
        var authorizedContract = contracts.findById(contractId)
                .orElseThrow(() -> new ResourceNotFoundException("Rental contract not found"));
        access.requireContractAccess(authorizedContract);
        UUID authorizedRoom = authorizedContract.getRoomId();

        // Payment reads Rental's contract context while verifying a top-up.
        var receipt = verify.get();
        return transactions.execute(status -> {
            var contract = contracts.findByIdForUpdate(contractId)
                    .orElseThrow(() -> new ResourceNotFoundException("Rental contract not found"));
            if (!authorizedRoom.equals(contract.getRoomId())) {
                throw conflict("Rental contract room changed during receipt verification");
            }
            locks.lockRoom(authorizedRoom);

            if (!authorizedRoom.equals(receipt.roomId())
                    || !receipt.customerId().equals(contract.getTenantProfile().getUserId())
                    || !Objects.equals(contract.getHoldId(), receipt.holdId())
                    || !Boolean.TRUE.equals(receipt.verified())
                    || !"OWNER_VERIFIED".equals(receipt.status())) {
                throw conflict("Receipt is unverified or does not match the rental contract");
            }

            var existing = deposits.findBySourceReceiptId(receipt.receiptId());
            if (existing.isPresent() && (!contractId.equals(existing.get().getContract().getId())
                    || !receipt.amount().equals(existing.get().getAppliedAmount()))) {
                throw conflict("Receipt has already been applied with different details");
            }

            long applied = deposits.sumAppliedAmountByContractId(contractId);
            long required = contract.getDepositRequired();
            if (applied < 0 || applied > required) {
                throw conflict("Invalid contract deposit balance");
            }
            if (existing.isEmpty()) {
                if (contract.getStatus() != ContractStatus.DRAFT || !Boolean.TRUE.equals(receipt.eligible())) {
                    throw conflict("DRAFT contract and eligible receipt required");
                }
                if (receipt.amount() > required - applied) {
                    throw conflict("Receipt exceeds remaining deposit");
                }
                DepositApplicationService.recordReceipt(
                        deposits, contract, contractId, receipt.receiptId(), receipt.amount());
                applied += receipt.amount();
            }
            return new DepositSummaryResponse(contractId, required, applied, required - applied);
        });
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
