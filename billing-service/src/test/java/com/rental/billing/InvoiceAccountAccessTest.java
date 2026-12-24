package com.rental.billing;

import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import com.rental.billing.entity.*;
import com.rental.billing.repository.*;
import com.rental.billing.service.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InvoiceAccountAccessTest {
    private final InvoiceRepository invoices=mock(InvoiceRepository.class);
    private final InvoiceLineRepository lines=mock(InvoiceLineRepository.class);
    private final JdbcTemplate jdbc=mock(JdbcTemplate.class);
    private final MeterPropertyVerifier property = mock(MeterPropertyVerifier.class);
    private final InvoiceAccountService accounts=new InvoiceAccountService(invoices,lines,jdbc,property);
    private final InvoiceService service=new InvoiceService(invoices,lines,mock(InvoiceContractVerifier.class),property,
            mock(com.rental.billing.notification.FinanceNotifications.class), null);
    private final String tenant=UUID.randomUUID().toString();

    @Test void tenantListAlwaysUsesAuthenticatedSubjectAndExcludesDrafts() {
        when(invoices.findByTenantUserIdAndStatusNotInOrderByCreatedAtDescIdDesc(tenant,List.of(InvoiceStatus.DRAFT, InvoiceStatus.CANCELLED),PageRequest.of(1,20)))
                .thenReturn(new PageImpl<>(List.of(),PageRequest.of(1,20),21));
        var page=accounts.mine(1,20,auth(tenant,"TENANT"));
        assertEquals(21,page.totalElements());assertEquals(2,page.totalPages());
        verify(invoices).findByTenantUserIdAndStatusNotInOrderByCreatedAtDescIdDesc(tenant,List.of(InvoiceStatus.DRAFT, InvoiceStatus.CANCELLED),PageRequest.of(1,20));
    }
    @Test void customerStaffAndOwnerCannotUseTenantList() {
        for(String role:List.of("CUSTOMER","STAFF","OWNER")) {
            assertEquals(403,assertThrows(ResponseStatusException.class,()->accounts.mine(0,20,auth(tenant,role))).getStatusCode().value());
        }
        verifyNoInteractions(invoices);
    }
    @Test void invalidPaginationIsRejectedBeforeQuery() {
        for(int[] values:List.of(new int[]{-1,20},new int[]{0,0},new int[]{0,101}))
            assertEquals(400,assertThrows(ResponseStatusException.class,()->accounts.mine(values[0],values[1],auth(tenant,"TENANT"))).getStatusCode().value());
        verifyNoInteractions(invoices);
    }
    @Test void tenantCannotReadAnotherTenantsInvoiceOrOwnDraft() {
        var foreign=invoice(UUID.randomUUID().toString());foreign.issue(LocalDate.now());
        when(invoices.findById(foreign.getId())).thenReturn(Optional.of(foreign));
        assertEquals(403,assertThrows(ResponseStatusException.class,()->service.findById(UUID.fromString(foreign.getId()),auth(tenant,"TENANT"))).getStatusCode().value());
        var draft=invoice(tenant);when(invoices.findById(draft.getId())).thenReturn(Optional.of(draft));
        assertEquals(403,assertThrows(ResponseStatusException.class,()->service.findById(UUID.fromString(draft.getId()),auth(tenant,"TENANT"))).getStatusCode().value());
        verifyNoInteractions(lines);
    }
    @Test void tenantCanReadOnlyOwnPublishedInvoice() {
        var invoice=invoice(tenant);invoice.issue(LocalDate.now());
        when(invoices.findById(invoice.getId())).thenReturn(Optional.of(invoice));
        when(lines.findByInvoice_IdOrderByIdAsc(invoice.getId())).thenReturn(List.of());
        assertEquals(invoice.getId(),service.findById(UUID.fromString(invoice.getId()),auth(tenant,"TENANT")).id());
    }
    @Test void tenantCannotReadOwnerDebtSummaryAndOwnerCannotReadTenantDebtEndpoint() {
        assertEquals(403,assertThrows(ResponseStatusException.class,()->accounts.debts(auth(tenant,"TENANT"),false)).getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,()->accounts.debts(auth(tenant,"OWNER"),true)).getStatusCode().value());
        verifyNoInteractions(jdbc);
    }
    @Test void historyRejectsForeignTenantDraftAndNonFinanceRolesBeforeLedgerQuery() {
        var ownDraft = invoice(tenant);
        var foreign = invoice(UUID.randomUUID().toString());
        foreign.issue(LocalDate.now());
        when(invoices.findById(ownDraft.getId())).thenReturn(Optional.of(ownDraft));
        when(invoices.findById(foreign.getId())).thenReturn(Optional.of(foreign));

        assertHistoryStatus(403, UUID.fromString(ownDraft.getId()), auth(tenant, "TENANT"));
        assertHistoryStatus(403, UUID.fromString(foreign.getId()), auth(tenant, "TENANT"));
        assertHistoryStatus(403, UUID.fromString(foreign.getId()), auth(tenant, "CUSTOMER"));
        doThrow(new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN))
                .when(property).verify(foreign.getRoomId(), foreign.getPropertyId());
        assertHistoryStatus(403, UUID.fromString(foreign.getId()), auth(tenant, "STAFF"));
        assertHistoryStatus(401, UUID.fromString(foreign.getId()), null);
        assertHistoryStatus(404, UUID.randomUUID(), auth(tenant, "OWNER"));
        verifyNoInteractions(jdbc);
    }

    private void assertHistoryStatus(int status, UUID id, Authentication actor) {
        var error = assertThrows(ResponseStatusException.class, () -> accounts.paymentHistory(id, actor));
        assertEquals(status, error.getStatusCode().value());
    }

    private Invoice invoice(String user) {
        return new Invoice(UUID.randomUUID().toString(),UUID.randomUUID().toString(),UUID.randomUUID().toString(),user,"2026-12",1000000L,UUID.randomUUID().toString());
    }
    private Authentication auth(String user,String role) {
        return new UsernamePasswordAuthenticationToken(user,null,List.of(new SimpleGrantedAuthority("ROLE_"+role)));
    }
}
