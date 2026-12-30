package com.rental.payment.config;

import com.rental.payment.controller.SettlementPaymentCommandController;
import com.rental.payment.service.SettlementPaymentEvidenceService;
import java.util.UUID;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SettlementPaymentCommandTest {
    @Test void disabledDoesNotWriteAndIdentityMustMatch() {
        var svc=mock(SettlementPaymentEvidenceService.class);
        var id=UUID.randomUUID(); var plan=new SettlementPaymentEvidenceService.Plan(id,UUID.randomUUID(),UUID.randomUUID(),100,0);
        var disabled=new SettlementPaymentCommandController(svc,false);
        assertThrows(ResponseStatusException.class,()->disabled.register(id,plan));
        assertThrows(ResponseStatusException.class,()->disabled.cancel(id,new SettlementPaymentCommandController.Fence(UUID.randomUUID())));
        assertThrows(ResponseStatusException.class,()->disabled.confirm(id,null,null));
        var enabled=new SettlementPaymentCommandController(svc,true);
        assertThrows(ResponseStatusException.class,()->enabled.register(UUID.randomUUID(),plan));
        verifyNoInteractions(svc);
        enabled.register(id,plan);
        verify(svc).registerTrustedPlan(plan);
    }
    @Test void writeScopeRequiresCorrectCallerAndCannotUseReadScope() {
        var correct=new UsernamePasswordAuthenticationToken("billing-settlement-payment","",List.of(new SimpleGrantedAuthority("SCOPE_payment.settlements.plan.write")));
        var reader=new UsernamePasswordAuthenticationToken("billing-settlement-payment","",List.of(new SimpleGrantedAuthority("SCOPE_payment.refunds.read")));
        var wrong=new UsernamePasswordAuthenticationToken("rental-payment-settlement","",List.of(new SimpleGrantedAuthority("SCOPE_payment.settlements.plan.write")));
        assertTrue(SettlementWorkloadSecurityConfig.allowed(correct,"billing-settlement-payment","payment.settlements.plan.write"));
        assertFalse(SettlementWorkloadSecurityConfig.allowed(reader,"billing-settlement-payment","payment.settlements.plan.write"));
        assertFalse(SettlementWorkloadSecurityConfig.allowed(wrong,"billing-settlement-payment","payment.settlements.plan.write"));
        assertFalse(SettlementWorkloadSecurityConfig.allowed(correct,"billing-settlement-payment","payment.settlements.cancel"));
    }
}