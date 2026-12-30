package com.rental.billing.service;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SettlementTerminalServiceTest {
    @Test void disabledCommandsCannotMutate(){
        var terminal=mock(SettlementTerminalStore.class);var executions=mock(SettlementExecutionStore.class);
        var ledger=mock(SettlementLedgerService.class);var rental=mock(RentalSettlementClient.class);var payment=mock(PaymentSettlementClient.class);
        var service=new SettlementTerminalService(terminal,executions,ledger,rental,payment,false);
        var owner=new UsernamePasswordAuthenticationToken(UUID.randomUUID().toString(),"",List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        assertThrows(ResponseStatusException.class,()->service.complete(UUID.randomUUID(),owner));
        assertThrows(ResponseStatusException.class,()->service.cancel(UUID.randomUUID(),owner));
        verifyNoInteractions(terminal,executions,ledger,rental,payment);
    }
    @Test void cancellationNeverAcceptsPendingOrConfirmed(){
        assertTrue(SettlementTerminalService.cancelled(100,"CANCELLED"));
        assertTrue(SettlementTerminalService.cancelled(0,"NOT_REQUIRED"));
        assertFalse(SettlementTerminalService.cancelled(100,"NOT_REQUIRED"));
        assertFalse(SettlementTerminalService.cancelled(100,"PENDING"));
        assertFalse(SettlementTerminalService.cancelled(100,"CONFIRMED"));
    }
}