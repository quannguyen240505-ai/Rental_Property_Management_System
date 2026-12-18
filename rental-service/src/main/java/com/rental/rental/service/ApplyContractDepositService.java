package com.rental.rental.service;

import java.util.UUID;
import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.DepositSummaryResponse;
import com.rental.rental.entity.*;
import com.rental.rental.repository.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ApplyContractDepositService {
    private final RentalContractRepository contracts;
    private final ContractDepositRepository deposits;
    private final RentalContractAccessService access;
    private final PaymentReceiptClient payment;
    private final RoomActivationLockManager locks;
    public ApplyContractDepositService(RentalContractRepository contracts, ContractDepositRepository deposits,
            RentalContractAccessService access, PaymentReceiptClient payment, RoomActivationLockManager locks) {
        this.contracts=contracts; this.deposits=deposits; this.access=access; this.payment=payment; this.locks=locks;
    }
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DepositSummaryResponse apply(UUID contractId, UUID receiptId) {
        return applyReceipt(contractId,receiptId,false);
    }
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public DepositSummaryResponse applyTopup(UUID contractId, UUID receiptId) {
        return applyReceipt(contractId,receiptId,true);
    }
    private DepositSummaryResponse applyReceipt(UUID contractId,UUID receiptId,boolean topup) {
        var contract = contracts.findByIdForUpdate(contractId).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Contract not found"));
        access.requireContractAccess(contract);
        // Same room lock across contracts prevents a receipt being raced into two contracts.
        locks.lockRoom(contract.getRoomId());
        var receipt = topup ? payment.verifyTopup(contractId,receiptId) : payment.verify(receiptId);
        if (!contract.getRoomId().equals(receipt.roomId()) || contract.getTenantProfile().getUserId() == null
                || !contract.getTenantProfile().getUserId().equals(receipt.customerId())
                || (contract.getHoldId() != null && !contract.getHoldId().equals(receipt.holdId())))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Receipt room/customer/hold mismatch");
        var existing = deposits.findBySourceReceiptId(receiptId);
        if (existing.isPresent()) {
            if (!existing.get().getContract().getId().equals(contractId))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Receipt already applied to another contract");
            return summary(contract);
        }
        if (contract.getStatus() != ContractStatus.DRAFT || !Boolean.TRUE.equals(receipt.verified())
                || !Boolean.TRUE.equals(receipt.eligible()) || !"OWNER_VERIFIED".equals(receipt.status()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "DRAFT contract and eligible OWNER_VERIFIED receipt required");
        long applied = applied(contractId);
        if (applied < 0 || applied > contract.getDepositRequired())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Invalid contract deposit balance");
        if (receipt.amount() > contract.getDepositRequired() - applied)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Receipt exceeds remaining deposit");
        var deposit = new ContractDeposit();
        deposit.setContract(contract); deposit.setSourceReceiptId(receiptId); deposit.setAppliedAmount(receipt.amount());
        deposits.saveAndFlush(deposit);
        deposits.incrementBalanceVersion(RentalFinanceOperationStore.bytes(contractId));
        if (!topup) contract.setHoldId(receipt.holdId());
        contracts.saveAndFlush(contract);
        return summary(contract);
    }
    private long applied(UUID id) {
        Long value = deposits.sumAppliedAmountByContractId(id); return value == null ? 0L : value;
    }
    private DepositSummaryResponse summary(RentalContract c) {
        long sum=applied(c.getId());
        return new DepositSummaryResponse(c.getId(), c.getDepositRequired(), sum, Math.max(0L,c.getDepositRequired()-sum));
    }
}
