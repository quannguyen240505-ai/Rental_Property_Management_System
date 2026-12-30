package com.rental.payment;

import com.rental.payment.entity.DepositPaymentMethod;
import com.rental.payment.entity.DepositReceipt;
import com.rental.payment.entity.DepositReceiptStatus;
import com.rental.payment.integration.DepositHoldVerifier;
import com.rental.payment.repository.DepositReceiptRepository;
import com.rental.payment.service.DepositReceiptService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PersonalReceiptAccessTest {
    private final DepositReceiptRepository repository = mock(DepositReceiptRepository.class);
    private final DepositHoldVerifier verifier = mock(DepositHoldVerifier.class);
    private final DepositReceiptService service = new DepositReceiptService(repository, verifier);
    private final UUID user = UUID.randomUUID();

    private UsernamePasswordAuthenticationToken actor(String name, String role) {
        return new UsernamePasswordAuthenticationToken(name, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    @Test void samePrincipalKeepsAllHistoricalStatesAfterTenantPromotionWithoutWrites() {
        var receipts = java.util.Arrays.stream(DepositReceiptStatus.values()).map(status ->
                new DepositReceipt(UUID.randomUUID(), "DC-" + status, UUID.randomUUID(), UUID.randomUUID(),
                        UUID.randomUUID(), user, UUID.randomUUID(), 500000L, DepositPaymentMethod.CASH,
                        status, null, LocalDateTime.now(), LocalDateTime.now())).toList();
        when(repository.byCustomer(user)).thenReturn(receipts);
        var before = service.mine(actor(user.toString(), "CUSTOMER"));
        var after = service.mine(actor(user.toString(), "TENANT"));
        assertEquals(before, after);
        assertEquals(DepositReceiptStatus.values().length, after.size());
        assertTrue(after.stream().allMatch(row -> row.receipt().customerId().equals(user)));
        verify(repository, times(2)).byCustomer(user);
        for (var receipt : receipts) verify(repository, times(2)).customerConfirmed(receipt.id());
        verifyNoMoreInteractions(repository);
        verifyNoInteractions(verifier);
    }

    @ParameterizedTest @ValueSource(strings = {"OWNER", "STAFF", "UNRECOGNIZED"})
    void unrelatedRolesCannotReadPersonalReceipts(String role) {
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.mine(actor(user.toString(), role))).getStatusCode().value());
        verifyNoInteractions(repository, verifier);
    }

    @ParameterizedTest @ValueSource(strings = {"CUSTOMER", "TENANT"})
    void nonCanonicalPrincipalCannotReachRepository(String role) {
        assertEquals(401, assertThrows(ResponseStatusException.class,
                () -> service.mine(actor("1-1-1-1-1", role))).getStatusCode().value());
        verifyNoInteractions(repository, verifier);
    }

    @Test void unauthenticatedTenantCannotRead() {
        var anonymous = new UsernamePasswordAuthenticationToken(user.toString(), null);
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.mine(anonymous)).getStatusCode().value());
        verifyNoInteractions(repository, verifier);
    }

    @Test void tenantCannotConfirmEvenTheirOwnReceipt() {
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.confirmCustomer(UUID.randomUUID(), actor(user.toString(), "TENANT")))
                .getStatusCode().value());
        verifyNoInteractions(repository, verifier);
    }
}
