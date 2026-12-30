package com.rental.payment;

import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import com.rental.payment.entity.*;
import com.rental.payment.integration.ContractDepositContextClient;
import com.rental.payment.integration.ContractDepositContextClient.Context;
import com.rental.payment.repository.*;
import com.rental.payment.repository.ContractDepositTopupRepository.Receipt;
import com.rental.payment.service.ContractDepositTopupService;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ContractDepositTopupServiceTest {
    final UUID contract=UUID.randomUUID(),property=UUID.randomUUID(),room=UUID.randomUUID(),
            customer=UUID.randomUUID(),ownerId=UUID.randomUUID(),hold=UUID.randomUUID(),key=UUID.randomUUID();
    ContractDepositTopupRepository repo;
    DepositReceiptRepository holds;
    ContractDepositContextClient context;
    ContractDepositTopupService service;
    UsernamePasswordAuthenticationToken owner;
    Context draft;
    @BeforeEach void setup() {
        repo=mock(ContractDepositTopupRepository.class); holds=mock(DepositReceiptRepository.class);
        context=mock(ContractDepositContextClient.class); service=new ContractDepositTopupService(repo,holds,context);
        owner=auth("OWNER"); draft=new Context(contract,property,room,customer,hold,2000000L,"DRAFT");
        when(context.load(contract,true)).thenReturn(draft); when(context.load(contract,false)).thenReturn(draft);
        when(repo.list(contract)).thenReturn(List.of());
        when(holds.findByHoldId(hold)).thenReturn(Optional.of(new DepositReceipt(UUID.randomUUID(),"DC-base",property,
                room,hold,customer,ownerId,1000000L,DepositPaymentMethod.CASH,DepositReceiptStatus.OWNER_VERIFIED,
                null,LocalDateTime.now(),LocalDateTime.now())));
    }
    UsernamePasswordAuthenticationToken auth(String role) {
        return new UsernamePasswordAuthenticationToken(ownerId.toString(),"",List.of(new SimpleGrantedAuthority("ROLE_"+role)));
    }
    ContractDepositTopupService.Request request(long amount) {
        return new ContractDepositTopupService.Request(amount,DepositPaymentMethod.CASH,null,key);
    }
    Receipt receipt(long amount,String status) {
        return new Receipt(UUID.randomUUID(),contract,property,room,customer,hold,ownerId,amount,
                DepositPaymentMethod.CASH,null,key,status);
    }
    @Test void collectsNewReceiptWithoutChangingOriginalHoldReceipt() {
        Receipt r=service.collect(contract,request(1000000L),owner);
        assertEquals("REPORTED",r.status()); assertEquals(1000000L,r.amount()); assertEquals(contract,r.contractId());
        var order=inOrder(repo,context); order.verify(repo).lock(contract); order.verify(context).load(contract,true);
        order.verify(repo).list(contract); order.verify(repo).insert(r); order.verify(repo).audit(r.id(),ownerId,"COLLECTED");
        verify(holds,never()).insert(any()); verify(holds,never()).verifyOwner(any(),any());
    }
    @Test void identicalRetryDoesNotCollectOrAuditTwice() {
        Receipt r=receipt(1000000L,"OWNER_VERIFIED"); when(repo.list(contract)).thenReturn(List.of(r));
        assertEquals(r,service.collect(contract,request(1000000L),owner));
        verify(repo,never()).insert(any()); verify(repo,never()).audit(any(),any(),any());
    }
    @Test void changedRetryIsRejected() {
        when(repo.list(contract)).thenReturn(List.of(receipt(500000L,"REPORTED")));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->service.collect(contract,request(1000000L),owner)).getStatusCode().value());
        verify(repo,never()).insert(any());
    }
    @Test void pendingReceiptsAlsoReserveUncollectedBalance() {
        Receipt r=receipt(600000L,"REPORTED"); when(repo.list(contract)).thenReturn(List.of(r));
        var newRequest=new ContractDepositTopupService.Request(500000L,DepositPaymentMethod.CASH,null,UUID.randomUUID());
        assertEquals("TOPUP_EXCEEDS_UNCOLLECTED_DEPOSIT",assertThrows(ResponseStatusException.class,
                ()->service.collect(contract,newRequest,owner)).getReason()); verify(repo,never()).insert(any());
    }
    @Test void neverUsesRentalAppliedBalanceToSubtractAnAppliedTopupTwice() {
        Receipt r=receipt(600000L,"OWNER_VERIFIED"); when(repo.list(contract)).thenReturn(List.of(r));
        var newRequest=new ContractDepositTopupService.Request(400000L,DepositPaymentMethod.BANK_TRANSFER,null,UUID.randomUUID());
        assertEquals(400000L,service.collect(contract,newRequest,owner).amount());
    }
    @Test void directDraftContractCanCollectWithoutAFabricatedHold() {
        when(context.load(contract,true)).thenReturn(new Context(contract,property,room,customer,null,2000000L,"DRAFT"));
        assertNull(service.collect(contract,request(2000000L),owner).holdId()); verifyNoInteractions(holds);
    }
    @Test void ownerVerificationIsExplicitAndAuditedOnce() {
        Receipt r = new Receipt(UUID.randomUUID(), contract, property, room, customer, hold, ownerId,
                1000000L, DepositPaymentMethod.CASH, null, key, "REPORTED", LocalDateTime.now());
        when(repo.list(contract)).thenReturn(List.of(r));
        assertEquals("OWNER_VERIFIED",service.verify(contract,r.id(),owner).status());
        verify(repo).verify(r.id(),ownerId); verify(repo).audit(r.id(),ownerId,"OWNER_VERIFIED");
    }
    @Test void cashWithoutCustomerConfirmationCannotBeOwnerVerified() {
        Receipt r = receipt(1000000L, "REPORTED");
        when(repo.list(contract)).thenReturn(List.of(r));
        assertEquals("TOPUP_CASH_CONFIRMATION_REQUIRED", assertThrows(ResponseStatusException.class,
                () -> service.verify(contract, r.id(), owner)).getReason());
        verify(repo, never()).verify(any(), any());
        verify(repo, never()).audit(any(), any(), any());
    }
    @Test void repeatedVerificationIsIdempotent() {
        Receipt r=receipt(1000000L,"OWNER_VERIFIED"); when(repo.list(contract)).thenReturn(List.of(r));
        assertEquals(r,service.verify(contract,r.id(),owner)); verify(repo,never()).verify(any(),any());
        verify(repo,never()).audit(any(),any(),any());
    }
    @Test void reportedReceiptCannotBeAppliedByRental() {
        Receipt r=receipt(1000000L,"REPORTED"); when(repo.list(contract)).thenReturn(List.of(r));
        var e=service.eligibility(contract,r.id(),owner); assertFalse(e.verified()); assertFalse(e.eligible());
    }
    @Test void receiptIsBoundToContractAndMatchingCustomer() {
        Receipt r=receipt(1000000L,"OWNER_VERIFIED");
        when(repo.list(contract)).thenReturn(List.of(new Receipt(r.id(),UUID.randomUUID(),property,room,customer,
                hold,ownerId,r.amount(),r.paymentMethod(),null,key,r.status())));
        assertEquals("TOPUP_CONTRACT_MISMATCH",assertThrows(ResponseStatusException.class,
                ()->service.eligibility(contract,r.id(),owner)).getReason());
    }
    @ParameterizedTest @ValueSource(strings={"STAFF","TENANT","CUSTOMER"})
    void nonOwnerCannotCollectVerifyOrRead(String role) {
        var auth=auth(role);
        assertThrows(ResponseStatusException.class,()->service.collect(contract,request(1),auth));
        assertThrows(ResponseStatusException.class,()->service.verify(contract,key,auth));
        assertThrows(ResponseStatusException.class,()->service.list(contract,auth));
        assertThrows(ResponseStatusException.class,()->service.eligibility(contract,key,auth));
        verifyNoInteractions(repo,context,holds);
    }
    @Test void dependencyFailureNeverWritesMoney() {
        when(context.load(contract,true)).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE));
        assertThrows(ResponseStatusException.class,()->service.collect(contract,request(1000000),owner));
        verify(repo,never()).insert(any()); verify(repo,never()).audit(any(),any(),any());
    }
    @Test void missingOriginalVerifiedReceiptPreventsTopupForHeldRoom() {
        when(holds.findByHoldId(hold)).thenReturn(Optional.empty());
        assertEquals("VERIFIED_HOLD_RECEIPT_REQUIRED",assertThrows(ResponseStatusException.class,
                ()->service.collect(contract,request(1000000),owner)).getReason()); verify(repo,never()).insert(any());
    }
    @Test void eligibilityForDirectContractPreservesNullHold() {
        Context direct = new Context(contract, property, room, customer, null, 2000000L, "DRAFT");
        when(context.load(contract, false)).thenReturn(direct);
        when(context.load(contract, true)).thenReturn(direct);
        Receipt r = new Receipt(UUID.randomUUID(), contract, property, room, customer, null, ownerId,
                1000000L, DepositPaymentMethod.CASH, null, key, "OWNER_VERIFIED");
        when(repo.list(contract)).thenReturn(List.of(r));
        var eligibility = service.eligibility(contract, r.id(), owner);
        assertNull(eligibility.holdId());
        assertTrue(eligibility.verified());
        assertTrue(eligibility.eligible());
        verifyNoInteractions(holds);
        verify(repo, never()).insert(any());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void heldContractRejectsNullOrDifferentReceiptHold(boolean differentHold) {
        Receipt r = new Receipt(UUID.randomUUID(), contract, property, room, customer,
                differentHold ? UUID.randomUUID() : null, ownerId, 1000000L,
                DepositPaymentMethod.CASH, null, key, "OWNER_VERIFIED");
        when(repo.list(contract)).thenReturn(List.of(r));
        assertEquals("TOPUP_CONTRACT_MISMATCH", assertThrows(ResponseStatusException.class,
                () -> service.eligibility(contract, r.id(), owner)).getReason());
        verify(repo, never()).insert(any());
        verify(repo, never()).verify(any(), any());
    }

    @Test void activeContractEligibilityRetainsHoldWithoutRecheckingMutableHoldState() {
        Receipt r = receipt(1000000L, "OWNER_VERIFIED");
        when(repo.list(contract)).thenReturn(List.of(r));
        when(context.load(contract, false)).thenReturn(
                new Context(contract, property, room, customer, hold, 2000000L, "ACTIVE"));
        var eligibility = service.eligibility(contract, r.id(), owner);
        assertEquals(hold, eligibility.holdId());
        assertTrue(eligibility.verified());
        assertFalse(eligibility.eligible());
        verify(context, never()).load(contract, true);
        verifyNoInteractions(holds);
        verify(repo, never()).insert(any());
        verify(repo, never()).verify(any(), any());
    }
}
