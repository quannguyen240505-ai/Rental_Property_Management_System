package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.ContractDeposit;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.entity.TenantProfile;
import com.rental.rental.repository.ContractDepositRepository;
import com.rental.rental.repository.RentalContractRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ApplyContractDepositServiceTest {
    private final UUID contractId = UUID.randomUUID();
    private final UUID receiptId = UUID.randomUUID();
    private final UUID roomId = UUID.randomUUID();
    private final UUID customerId = UUID.randomUUID();
    private final UUID holdId = UUID.randomUUID();
    private final RentalContractRepository contracts = mock(RentalContractRepository.class);
    private final ContractDepositRepository deposits = mock(ContractDepositRepository.class);
    private final PaymentReceiptClient payment = mock(PaymentReceiptClient.class);
    private final RentalContractAccessService access = mock(RentalContractAccessService.class);
    private final RoomActivationLockManager locks = mock(RoomActivationLockManager.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final RentalContract contract = new RentalContract();
    private ApplyContractDepositService service;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(contract, "id", contractId);
        contract.setRoomId(roomId);
        contract.setStatus(ContractStatus.DRAFT);
        contract.setDepositRequired(500_000L);
        var tenant = new TenantProfile();
        tenant.setUserId(customerId);
        contract.setTenantProfile(tenant);
        when(contracts.findById(contractId)).thenReturn(Optional.of(contract));
        when(contracts.findByIdForUpdate(contractId)).thenReturn(Optional.of(contract));
        when(deposits.sumAppliedAmountByContractId(contractId)).thenReturn(0L);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service = new ApplyContractDepositService(contracts, deposits, access, payment, locks, transactions);
    }

    @Test
    void creditsVerifiedTopupAndAdvancesSettlementBalanceVersionOnce() {
        when(payment.verifyTopup(contractId, receiptId)).thenReturn(receipt(null, true));
        assertEquals(0L, service.applyTopup(contractId, receiptId).depositRemaining());
        assertNull(contract.getHoldId());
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
        ReflectionTestUtils.setField(other, "id", UUID.randomUUID());
        var previous = new ContractDeposit();
        previous.setContract(other);
        previous.setAppliedAmount(500_000L);
        when(deposits.findBySourceReceiptId(receiptId)).thenReturn(Optional.of(previous));
        assertConflict(() -> service.applyTopup(contractId, receiptId));
        verifyNoCredit();
    }

    @Test
    void rejectsReservationReceiptWithDifferentHold() {
        when(payment.verify(receiptId)).thenReturn(receipt(UUID.randomUUID(), true));
        assertConflict(() -> service.apply(contractId, receiptId));
        verifyNoCredit();
    }

    @Test
    void rejectsTopupThatPaymentHasNotMadeEligible() {
        when(payment.verifyTopup(contractId, receiptId)).thenReturn(receipt(null, false));
        assertConflict(() -> service.applyTopup(contractId, receiptId));
        verifyNoCredit();
    }

    @Test
    void appliesServerAmountAndRecalculatesSummary() {
        contract.setHoldId(holdId);
        when(payment.verify(receiptId)).thenReturn(receipt(holdId, true));

        var summary = service.apply(contractId, receiptId);

        assertEquals(500_000L, summary.depositApplied());
        assertEquals(0L, summary.depositRemaining());
        verify(deposits).save(argThat(deposit -> deposit.getAppliedAmount() == 500_000L
                && receiptId.equals(deposit.getSourceReceiptId())));
        verify(deposits).incrementBalanceVersion(RentalFinanceOperationStore.bytes(contractId));
        verify(locks).lockRoom(roomId);
        assertEquals(ContractStatus.DRAFT, contract.getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {"room", "customer", "hold", "unverified", "expired", "excess", "active", "balance"})
    void rejectsInvalidReceiptWithoutWriting(String failure) {
        contract.setHoldId(holdId);
        boolean verified = !failure.equals("unverified");
        when(payment.verify(receiptId)).thenReturn(new PaymentReceiptClient.Receipt(
                receiptId, failure.equals("hold") ? UUID.randomUUID() : holdId,
                failure.equals("room") ? UUID.randomUUID() : roomId,
                failure.equals("customer") ? UUID.randomUUID() : customerId,
                failure.equals("excess") ? 500_001L : 500_000L,
                verified ? "OWNER_VERIFIED" : "REPORTED", verified, !failure.equals("expired")));
        if (failure.equals("balance")) {
            when(deposits.sumAppliedAmountByContractId(contractId)).thenReturn(-1L);
        }
        if (failure.equals("active")) {
            contract.setStatus(ContractStatus.ACTIVE);
        }
        assertConflict(() -> service.apply(contractId, receiptId));
        verifyNoCredit();
    }

    @Test
    void retryOfInitialReceiptIsIdempotent() {
        contract.setHoldId(holdId);
        when(payment.verify(receiptId)).thenReturn(receipt(holdId, true));
        previousReceipt(500_000L);
        assertEquals(500_000L, service.apply(contractId, receiptId).depositApplied());
        verifyNoCredit();
    }

    @Test
    void refusesReceiptReplayWithDifferentAmount() {
        contract.setHoldId(holdId);
        when(payment.verify(receiptId)).thenReturn(receipt(holdId, true));
        previousReceipt(250_000L);
        assertConflict(() -> service.apply(contractId, receiptId));
        verifyNoCredit();
    }

    @Test
    void permissionFailureDoesNotCallPayment() {
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN)).when(access).requireContractAccess(contract);
        var failure = assertThrows(ResponseStatusException.class, () -> service.apply(contractId, receiptId));
        assertEquals(HttpStatus.FORBIDDEN, failure.getStatusCode());
        verifyNoInteractions(payment, transactions, locks, deposits);
    }

    @Test
    void appliesContractBoundTopupAfterInitialReceiptWithoutOverwritingHold() {
        contract.setHoldId(holdId);
        contract.setDepositRequired(1_000_000L);
        when(deposits.sumAppliedAmountByContractId(contractId)).thenReturn(500_000L);
        when(payment.verifyTopup(contractId, receiptId)).thenReturn(receipt(holdId, true));
        assertEquals(0L, service.applyTopup(contractId, receiptId).depositRemaining());
        assertEquals(holdId, contract.getHoldId());
        verify(payment, never()).verify(any());
        verify(deposits).incrementBalanceVersion(RentalFinanceOperationStore.bytes(contractId));
    }

    @Test
    void heldContractRejectsTopupWithMissingHold() {
        contract.setHoldId(holdId);
        when(payment.verifyTopup(contractId, receiptId)).thenReturn(receipt(null, true));
        assertConflict(() -> service.applyTopup(contractId, receiptId));
        verifyNoCredit();
    }

    @Test
    void unverifiedTopupCannotIncreaseDeposit() {
        contract.setHoldId(holdId);
        when(payment.verifyTopup(contractId, receiptId)).thenReturn(new PaymentReceiptClient.Receipt(
                receiptId, holdId, roomId, customerId, 500_000L, "REPORTED", false, false));
        assertConflict(() -> service.applyTopup(contractId, receiptId));
        verifyNoCredit();
    }

    @Test
    void appliedTopupReplaysAfterActivationWithoutChangingContractVersionOrHold() {
        contract.setStatus(ContractStatus.ACTIVE);
        contract.setHoldId(holdId);
        var version = contract.getVersion();
        previousReceipt(500_000L);
        when(payment.verifyTopup(contractId, receiptId)).thenReturn(receipt(holdId, false));

        assertEquals(500_000L, service.applyTopup(contractId, receiptId).depositApplied());
        assertEquals(version, contract.getVersion());
        assertEquals(holdId, contract.getHoldId());
        verify(contracts, never()).saveAndFlush(any());
        verifyNoCredit();
    }

    private void previousReceipt(long amount) {
        var previous = new ContractDeposit();
        previous.setContract(contract);
        previous.setSourceReceiptId(receiptId);
        previous.setAppliedAmount(amount);
        when(deposits.findBySourceReceiptId(receiptId)).thenReturn(Optional.of(previous));
        when(deposits.sumAppliedAmountByContractId(contractId)).thenReturn(amount);
    }

    private void assertConflict(Executable action) {
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class, action).getStatusCode());
    }

    private PaymentReceiptClient.Receipt receipt(UUID holdId, boolean eligible) {
        return new PaymentReceiptClient.Receipt(
                receiptId, holdId, roomId, customerId, 500_000L, "OWNER_VERIFIED", true, eligible);
    }

    private void verifyNoCredit() {
        verify(deposits, never()).save(any(ContractDeposit.class));
        verify(deposits, never()).saveAndFlush(any(ContractDeposit.class));
        verify(deposits, never()).incrementBalanceVersion(any(byte[].class));
    }
}
