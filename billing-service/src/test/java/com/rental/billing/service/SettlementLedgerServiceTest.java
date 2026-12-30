package com.rental.billing.service;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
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
}