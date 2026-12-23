package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.ContractDeposit;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.entity.TenantProfile;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.repository.ContractDepositRepository;
import com.rental.rental.repository.RentalContractRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ApplyContractDepositServiceTest {
    private final UUID contractId = UUID.randomUUID();
    private final UUID receiptId = UUID.randomUUID();
    private final UUID roomId = UUID.randomUUID();
    private final UUID customerId = UUID.randomUUID();
    private final RentalContractRepository contracts = mock(RentalContractRepository.class);
    private final ContractDepositRepository deposits = mock(ContractDepositRepository.class);
    private final PaymentReceiptClient payment = mock(PaymentReceiptClient.class);
    private final RentalContract contract = new RentalContract();
    private ApplyContractDepositService service;

    @BeforeEach
    void setUp() {
        org.springframework.test.util.ReflectionTestUtils.setField(contract, "id", contractId);
        contract.setRoomId(roomId);
        contract.setStatus(ContractStatus.DRAFT);
        contract.setDepositRequired(500_000L);
        var tenant = new TenantProfile();
        tenant.setUserId(customerId);
        contract.setTenantProfile(tenant);
        when(contracts.findByIdForUpdate(contractId)).thenReturn(Optional.of(contract));
        when(deposits.sumAppliedAmountByContractId(contractId)).thenReturn(0L);
        var transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service = new ApplyContractDepositService(contracts, deposits,
                mock(RentalContractAccessService.class), payment, mock(RoomActivationLockManager.class),
                transactions);
    }

    @Test
    void creditsVerifiedTopupAndAdvancesSettlementBalanceVersionOnce() {
        when(payment.verifyTopup(contractId, receiptId)).thenReturn(receipt(null, true));
        assertEquals(0L, service.applyTopup(contractId, receiptId).depositRemaining());
        verify(deposits).save(any(ContractDeposit.class));
        verify(deposits).incrementBalanceVersion(RentalFinanceOperationStore.bytes(contractId));
    }

    @Test
    void replayDoesNotCreditOrAdvanceVersionAgainAfterActivation() {
        contract.setStatus(ContractStatus.ACTIVE);
        when(payment.verifyTopup(contractId, receiptId)).thenReturn(receipt(null, false));
        var previous = new ContractDeposit();
        previous.setContract(contract);
        previous.setAppliedAmount(500_000L);
        when(deposits.findBySourceReceiptId(receiptId)).thenReturn(Optional.of(previous));
        when(deposits.sumAppliedAmountByContractId(contractId)).thenReturn(500_000L);
        assertEquals(0L, service.applyTopup(contractId, receiptId).depositRemaining());
        verifyNoCredit();
    }

    @Test
    void rejectsAnotherContractsReceipt() {
        when(payment.verifyTopup(contractId, receiptId)).thenReturn(receipt(null, true));
        var other = new RentalContract();
        org.springframework.test.util.ReflectionTestUtils.setField(other, "id", UUID.randomUUID());
        var previous = new ContractDeposit();
        previous.setContract(other);
        previous.setAppliedAmount(500_000L);
        when(deposits.findBySourceReceiptId(receiptId)).thenReturn(Optional.of(previous));
        assertThrows(ContractConflictException.class, () -> service.applyTopup(contractId, receiptId));
        verifyNoCredit();
    }

    @Test
    void rejectsReservationReceiptWithDifferentHold() {
        when(payment.verify(receiptId)).thenReturn(receipt(UUID.randomUUID(), true));
        assertThrows(ContractConflictException.class, () -> service.apply(contractId, receiptId));
        verifyNoCredit();
    }

    @Test
    void rejectsTopupThatPaymentHasNotMadeEligible() {
        when(payment.verifyTopup(contractId, receiptId)).thenReturn(receipt(null, false));
        assertThrows(ContractConflictException.class, () -> service.applyTopup(contractId, receiptId));
        verifyNoCredit();
    }

    private PaymentReceiptClient.Receipt receipt(UUID holdId, boolean eligible) {
        return new PaymentReceiptClient.Receipt(
                receiptId, holdId, roomId, customerId, 500_000L, "OWNER_VERIFIED", true, eligible);
    }

    private void verifyNoCredit() {
        verify(deposits, never()).save(any(ContractDeposit.class));
        verify(deposits, never()).incrementBalanceVersion(any(byte[].class));
    }
}
