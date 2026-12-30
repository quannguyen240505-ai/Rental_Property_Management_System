package com.rental.payment.config;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import static org.junit.jupiter.api.Assertions.*;

class SettlementWorkloadSecurityTest {
    @Test void checksBothClientAndScope() {
        var correct = new UsernamePasswordAuthenticationToken("rental-payment-settlement", "", List.of(new SimpleGrantedAuthority("SCOPE_payment.settlements.read")));
        assertTrue(SettlementWorkloadSecurityConfig.allowed(correct,"rental-payment-settlement","payment.settlements.read"));
        assertFalse(SettlementWorkloadSecurityConfig.allowed(correct,"billing-settlement-payment","payment.settlements.read"));
        assertFalse(SettlementWorkloadSecurityConfig.allowed(correct,"rental-payment-settlement","payment.deposits.read"));
    }
}