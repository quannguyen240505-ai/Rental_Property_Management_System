package com.rental.billing.service;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SettlementExecutionServiceTest {
    private final UUID id = UUID.randomUUID(), contract = UUID.randomUUID(), checkout = UUID.randomUUID();
    private final UUID receipt = UUID.randomUUID(), operation = UUID.randomUUID(), invoice = UUID.randomUUID();
    private final SettlementApprovalService.Plan plan = new SettlementApprovalService.Plan(id,contract,checkout,invoice,
            1,4,800,200,3000,800,200,2000,0,List.of(new RentalSettlementClient.ReceiptAllocation(receipt,3000)),
            List.of(),List.of(),List.of());
    private final SettlementExecutionStore.State pending = new SettlementExecutionStore.State(plan,"PROCESSING",
            new SettlementExecutionStore.Execution(id,"HOLD_PENDING",operation,4,3000,null));
    private final RentalSettlementClient.Ack ack = new RentalSettlementClient.Ack(UUID.randomUUID(),operation,id,contract,
            "HELD",3000L,"2026-12-14T00:00:00Z");
    private final TestingAuthenticationToken owner = new TestingAuthenticationToken(UUID.randomUUID().toString(), "", "ROLE_OWNER");
    @Test void retryUsesExactlyThePersistedCommandAfterLostResponse() {
        var store = mock(SettlementExecutionStore.class); var rental = mock(RentalSettlementClient.class);
        var payment = mock(PaymentSettlementClient.class);
        var service = new SettlementExecutionService(store,rental,payment,true);
        var request = SettlementExecutionService.holdRequest(pending);
        when(store.read(id)).thenReturn(pending);
        when(rental.hold(contract,id,request)).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)).thenReturn(ack);
        var held = new SettlementExecutionStore.State(plan,"PROCESSING",new SettlementExecutionStore.Execution(id,"HELD",operation,4,3000,ack.ackId()));
        when(store.recordHold(id,ack)).thenReturn(held);
        assertThrows(ResponseStatusException.class, () -> service.start(id,owner));
        verify(store,never()).recordHold(any(),any());
        assertEquals(held,service.start(id,owner));
        verify(rental,times(2)).hold(contract,id,request);
        verifyNoInteractions(payment);
        verify(rental,never()).balance(any());
    }
    @Test void wrongAmountOrOperationNeverPersistsAck() {
        var wrong = new RentalSettlementClient.Ack(ack.ackId(),operation,id,contract,"HELD",2999L,ack.committedAt());
        assertThrows(ResponseStatusException.class, () -> SettlementExecutionService.validateHoldAck(pending,wrong));
        var wrongOperation = new RentalSettlementClient.Ack(ack.ackId(),UUID.randomUUID(),id,contract,"HELD",3000L,ack.committedAt());
        assertThrows(ResponseStatusException.class, () -> SettlementExecutionService.validateHoldAck(pending,wrongOperation));
        assertDoesNotThrow(() -> SettlementExecutionService.validateHoldAck(pending,ack));
    }
    @Test void disabledAndNonOwnerDoNotInvokeRemoteOrDatabase() {
        var store = mock(SettlementExecutionStore.class); var rental = mock(RentalSettlementClient.class);
        var payment = mock(PaymentSettlementClient.class);
        assertThrows(ResponseStatusException.class, () -> new SettlementExecutionService(store,rental,payment,false).start(id,owner));
        var staff = new TestingAuthenticationToken(UUID.randomUUID().toString(),"","ROLE_STAFF");
        assertThrows(ResponseStatusException.class, () -> new SettlementExecutionService(store,rental,payment,true).start(id,staff));
        verifyNoInteractions(store,rental,payment);
    }
    @Test void alreadyHeldDoesNotRepeatOperation() {
        var store = mock(SettlementExecutionStore.class); var rental = mock(RentalSettlementClient.class);
        var payment = mock(PaymentSettlementClient.class);
        var held = new SettlementExecutionStore.State(plan,"PROCESSING",new SettlementExecutionStore.Execution(id,"HELD",operation,4,3000,ack.ackId()));
        when(store.read(id)).thenReturn(held);
        assertEquals(held,new SettlementExecutionService(store,rental,payment,true).start(id,owner));
        verifyNoInteractions(rental,payment);
    }
}