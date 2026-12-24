package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.*;
import com.rental.rental.repository.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ApplyContractDepositServiceTest {
    RentalContractRepository contracts;
    ContractDepositRepository deposits;
    RentalContractAccessService access;
    PaymentReceiptClient payment;
    RoomActivationLockManager locks;
    ApplyContractDepositService service;
    RentalContract contract;
    UUID contractId=UUID.randomUUID(), receiptId=UUID.randomUUID(), room=UUID.randomUUID(), user=UUID.randomUUID(), hold=UUID.randomUUID();
    @BeforeEach void setup(){
        contracts=mock(RentalContractRepository.class);deposits=mock(ContractDepositRepository.class);
        access=mock(RentalContractAccessService.class);payment=mock(PaymentReceiptClient.class);locks=mock(RoomActivationLockManager.class);
        service=new ApplyContractDepositService(contracts,deposits,access,payment,locks);
        contract=new RentalContract();ReflectionTestUtils.setField(contract,"id",contractId);
        contract.setRoomId(room);contract.setDepositRequired(1000000L);contract.setHoldId(hold);
        var tenant=new TenantProfile();tenant.setUserId(user);contract.setTenantProfile(tenant);
        when(contracts.findByIdForUpdate(contractId)).thenReturn(Optional.of(contract));
        when(deposits.findBySourceReceiptId(receiptId)).thenReturn(Optional.empty());
        when(payment.verify(receiptId)).thenReturn(receipt(room,user,hold,1000000L,true,true));
    }
    PaymentReceiptClient.Receipt receipt(UUID r,UUID u,UUID h,long amount,boolean verified,boolean eligible){
        return new PaymentReceiptClient.Receipt(receiptId,h,r,u,amount,verified?"OWNER_VERIFIED":"REPORTED",verified,eligible);
    }
    @Test void appliesServerAmountAndRecalculatesSummary(){
        when(deposits.sumAppliedAmountByContractId(contractId)).thenReturn(0L,1000000L);
        var summary=service.apply(contractId,receiptId);
        assertEquals(1000000L,summary.depositApplied());assertEquals(0L,summary.depositRemaining());
        verify(deposits).saveAndFlush(argThat(d->d.getAppliedAmount()==1000000L&&d.getSourceReceiptId().equals(receiptId)));
        verify(locks).lockRoom(room);assertEquals(ContractStatus.DRAFT,contract.getStatus());
    }
    @ParameterizedTest @ValueSource(strings={"room","customer","hold","unverified","expired","excess","active","balance"})
    void rejectsInvalidReceiptWithoutWriting(String failure){
        when(payment.verify(receiptId)).thenReturn(receipt(
            failure.equals("room")?UUID.randomUUID():room,
            failure.equals("customer")?UUID.randomUUID():user,
            failure.equals("hold")?UUID.randomUUID():hold,
            failure.equals("excess")?1000001L:1000000L,
            !failure.equals("unverified"),!failure.equals("expired")));
        if(failure.equals("balance"))when(deposits.sumAppliedAmountByContractId(contractId)).thenReturn(-1L);
        if(failure.equals("active"))contract.setStatus(ContractStatus.ACTIVE);
        assertThrows(ResponseStatusException.class,()->service.apply(contractId,receiptId));
        verify(deposits,never()).saveAndFlush(any());
    }
    @Test void retryIsIdempotent(){
        var old=new ContractDeposit();old.setContract(contract);old.setSourceReceiptId(receiptId);old.setAppliedAmount(1000000L);
        when(deposits.findBySourceReceiptId(receiptId)).thenReturn(Optional.of(old));
        when(deposits.sumAppliedAmountByContractId(contractId)).thenReturn(1000000L);
        assertEquals(1000000L,service.apply(contractId,receiptId).depositApplied());
        verify(deposits,never()).saveAndFlush(any());
    }
    @Test void cannotReuseReceiptOnOtherContract(){
        var other=new RentalContract();ReflectionTestUtils.setField(other,"id",UUID.randomUUID());
        var old=new ContractDeposit();old.setContract(other);
        when(deposits.findBySourceReceiptId(receiptId)).thenReturn(Optional.of(old));
        assertThrows(ResponseStatusException.class,()->service.apply(contractId,receiptId));
        verify(deposits,never()).saveAndFlush(any());
    }
    @Test void permissionFailureDoesNotCallPayment(){
        doThrow(new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN)).when(access).requireContractAccess(contract);
        assertThrows(ResponseStatusException.class,()->service.apply(contractId,receiptId));
        verify(payment,never()).verify(any());verify(deposits,never()).saveAndFlush(any());
    }
    @Test void appliesContractBoundTopupAfterInitialReceiptWithoutOverwritingHold() {
        when(payment.verifyTopup(contractId,receiptId)).thenReturn(receipt(room,user,hold,500000L,true,true));
        when(deposits.sumAppliedAmountByContractId(contractId)).thenReturn(500000L,1000000L);
        assertEquals(0L,service.applyTopup(contractId,receiptId).depositRemaining());
        assertEquals(hold,contract.getHoldId());
        verify(payment,never()).verify(any());
    }
    @Test void directContractCanApplyTopupWithoutAFakeHold() {
        contract.setHoldId(null);
        when(payment.verifyTopup(contractId,receiptId)).thenReturn(receipt(room,user,null,1000000L,true,true));
        when(deposits.sumAppliedAmountByContractId(contractId)).thenReturn(0L,1000000L);
        assertEquals(0L,service.applyTopup(contractId,receiptId).depositRemaining());
        assertNull(contract.getHoldId());
    }
    @Test void unverifiedTopupCannotIncreaseDeposit() {
        when(payment.verifyTopup(contractId,receiptId)).thenReturn(receipt(room,user,hold,1000000L,false,false));
        assertThrows(ResponseStatusException.class,()->service.applyTopup(contractId,receiptId));
        verify(deposits,never()).saveAndFlush(any());
    }
    @Test void appliedTopupReplaysAfterActivationWithoutWritingOrChangingVersion() {
        contract.setStatus(ContractStatus.ACTIVE);
        var version = contract.getVersion();
        var old = new ContractDeposit();
        old.setContract(contract); old.setSourceReceiptId(receiptId); old.setAppliedAmount(500000L);
        when(deposits.findBySourceReceiptId(receiptId)).thenReturn(Optional.of(old));
        when(deposits.sumAppliedAmountByContractId(contractId)).thenReturn(500000L);
        when(payment.verifyTopup(contractId, receiptId)).thenReturn(receipt(room, user, hold, 500000L, true, false));
        assertEquals(500000L, service.applyTopup(contractId, receiptId).depositApplied());
        assertEquals(version, contract.getVersion());
        assertEquals(hold, contract.getHoldId());
        verify(deposits, never()).saveAndFlush(any());
        verify(contracts, never()).saveAndFlush(any());
    }
}
