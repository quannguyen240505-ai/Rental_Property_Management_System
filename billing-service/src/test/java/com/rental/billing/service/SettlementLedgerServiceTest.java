package com.rental.billing.service;

import java.util.List;
import java.util.UUID;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SettlementLedgerServiceTest {
    @Test void finalityRequiresExactAmountAndEvidence() {
        assertTrue(SettlementLedgerService.finalized(0,0L,"NOT_REQUIRED",List.of(),true));
        assertTrue(SettlementLedgerService.finalized(100,100L,"CONFIRMED",List.of("proof"),true));
        assertFalse(SettlementLedgerService.finalized(100,100L,"PENDING",List.of("proof"),true));
        assertFalse(SettlementLedgerService.finalized(100,99L,"CONFIRMED",List.of("proof"),true));
        assertFalse(SettlementLedgerService.finalized(100,100L,"CONFIRMED",List.of(),true));
        assertFalse(SettlementLedgerService.finalized(100,100L,"CONFIRMED",List.of("proof"),false));
    }
    @Test void disabledCannotMutate() {
        var store=mock(SettlementLedgerStore.class);var execution=mock(SettlementExecutionStore.class);
        var rental=mock(RentalSettlementClient.class);var payment=mock(PaymentSettlementClient.class);
        var service=new SettlementLedgerService(store,execution,rental,payment,false);
        var owner=new UsernamePasswordAuthenticationToken(UUID.randomUUID().toString(),"",List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        assertThrows(ResponseStatusException.class,()->service.advance(UUID.randomUUID(),owner));
        verifyNoInteractions(store,execution,rental,payment);
    }
    @Test void referencesCannotBeBlankOrDuplicated() {
        assertFalse(SettlementLedgerService.validReferences(List.of("a","a")));
        assertFalse(SettlementLedgerService.validReferences(List.of(" ")));
        assertTrue(SettlementLedgerService.validReferences(List.of("a","b")));
    }
    @Test void reloadFetchesExistingPaymentProofWithoutFinancialCommands() {
        var store = mock(SettlementLedgerStore.class);
        var execution = mock(SettlementExecutionStore.class);
        var rental = mock(RentalSettlementClient.class);
        var payment = mock(PaymentSettlementClient.class);
        var service = new SettlementLedgerService(store, execution, rental, payment, false);
        var owner = new UsernamePasswordAuthenticationToken(UUID.randomUUID().toString(), "",
                List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        UUID id = UUID.randomUUID(), checkout = UUID.randomUUID(), contract = UUID.randomUUID();
        var billing = new SettlementLedgerStore.Verification(id, checkout, contract, "PROCESSING",
                5000, 0, 5000, 0, 0, List.of("offset"), null, false, null, false, null, false, true);
        var refundProof = new PaymentSettlementClient.ConfirmationProof(UUID.randomUUID(), UUID.randomUUID(),
                "REFUND", 5000L, "CASH", "refund-receipt", Instant.now());
        var proof = new PaymentSettlementClient.Verification(id, checkout, contract, 5000L, 0L,
                "CONFIRMED", "NOT_REQUIRED", List.of(refundProof.id().toString()), List.of(), Instant.now(), false,
                null, false, true, true, refundProof, null);
        when(store.verification(id)).thenReturn(billing);
        when(payment.verification(id)).thenReturn(proof);
        assertEquals(new SettlementLedgerService.Progress(billing, proof), service.readProgress(id, owner));
        verify(store).verification(id);
        verify(payment).verification(id);
        verifyNoMoreInteractions(store, payment);
        verifyNoInteractions(execution, rental);
    }

    @Test void reloadShowsBillingWhenPaymentPlanHasNotBeenRegistered() {
        var store = mock(SettlementLedgerStore.class);
        var payment = mock(PaymentSettlementClient.class);
        var service = new SettlementLedgerService(store, mock(SettlementExecutionStore.class),
                mock(RentalSettlementClient.class), payment, true);
        var owner = new UsernamePasswordAuthenticationToken(UUID.randomUUID().toString(), "",
                List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        UUID id = UUID.randomUUID();
        var billing = new SettlementLedgerStore.Verification(id, UUID.randomUUID(), UUID.randomUUID(),
                "PROCESSING", 5000, 0, 5000, 0, 0, List.of("offset"), null, false, null, false, null, false, true);
        when(store.verification(id)).thenReturn(billing);
        when(payment.verification(id)).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND));
        assertEquals(new SettlementLedgerService.Progress(billing, null), service.readProgress(id, owner));
        verify(payment).verification(id);
        verifyNoMoreInteractions(payment);
    }
}
