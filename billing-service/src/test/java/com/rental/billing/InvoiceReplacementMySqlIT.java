package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import com.rental.billing.controller.InvoiceController;
import com.rental.billing.dto.InvoiceLineRequest;
import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.entity.Invoice;
import com.rental.billing.entity.InvoiceLineType;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.service.InvoiceAccountService;
import com.rental.billing.service.ManualInvoicePaymentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class InvoiceReplacementMySqlIT extends MySqlIntegrationTestSupport {
    @Autowired InvoiceController controller;
    @Autowired InvoiceAccountService accounts;
    @Autowired ManualInvoicePaymentService payments;

    @Test
    void legacyApiRejectsReplacementAndHistoricalReplacementChainRemainsReadable() throws Exception {
        UUID tenantId = UUID.randomUUID();
        var tenant = auth(tenantId, "TENANT");
        var initial = seedHistoricalDraft(request(UUID.randomUUID(), tenantId, "2026-11", null, "Original rent"), owner);
        assertEquals(InvoiceStatus.DRAFT, initial.status());
        assertNull(initial.replacesInvoiceId());
        var cancelled = invoices.cancel(id(initial), "Incorrect lines", owner);

        var http = MockMvcBuilders.standaloneSetup(controller).build();
        http.perform(post("/api/invoices").principal(owner).contentType("application/json").content("""
                {"propertyId":"%s","roomId":"%s","contractId":"%s","tenantUserId":"%s",
                 "billingPeriod":"2026-11","replacesInvoiceId":"%s",
                 "lines":[{"lineType":"RENT","description":"Corrected rent","quantity":1,"unitPrice":150}]}
                """.formatted(propertyId, roomId, initial.contractId(), tenantId, initial.id())))
                .andExpect(status().isConflict());
        assertEquals(1, invoices.list(UUID.fromString(initial.contractId()), "2026-11", owner).size());
        var first = seedHistoricalDraft(new InvoiceRequest(UUID.fromString(propertyId), UUID.fromString(roomId),
                UUID.fromString(initial.contractId()), tenantId, "2026-11", id(initial),
                List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "Corrected rent", BigDecimal.ONE, 150L))), owner);
        assertNotEquals(initial.id(), first.id());
        assertEquals(initial.id(), first.replacesInvoiceId());
        assertEquals(150L, first.totalAmount());
        assertNull(first.issueDate());
        assertNull(first.dueDate());
        assertNull(first.originalDueDate());
        assertEquals(0L, first.paidAmount());
        assertEquals(0L, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id = ?", first.id()));
        assertEquals(0L, count("SELECT COUNT(*) FROM invoice_payment_extensions WHERE invoice_id = ?", first.id()));
        assertEquals(cancelled, invoices.findById(id(initial), owner));
        assertEquals(initial.lines(), cancelled.lines());

        var cancelledFirst = invoices.cancel(id(first), "Second correction", owner);
        expectStatus(409, () -> invoices.create(replace(initial, "Used predecessor"), owner));
        var second = seedHistoricalDraft(replace(first, "Final rent"), owner);
        assertEquals(first.id(), second.replacesInvoiceId());
        assertEquals(cancelledFirst, invoices.findById(id(first), owner));
        assertEquals(3, invoices.list(UUID.fromString(initial.contractId()), "2026-11", owner).size());
        assertEquals(List.of(), accounts.mine(0, 20, tenant).content());
        assertEquals(0L, accounts.debts(tenant, true).outstandingAmount());
        expectStatus(403, () -> invoices.findById(id(initial), tenant));
        var issued = issueHistoricalFixture(id(second), owner);
        assertEquals(issued.issueDate().plusDays(5), issued.dueDate());
        assertEquals(issued.dueDate(), issued.originalDueDate());
        assertEquals(List.of(issued), accounts.mine(0, 20, tenant).content());
        assertEquals(issued.totalAmount().longValue(), accounts.debts(tenant, true).outstandingAmount());
        assertEquals(1L, accounts.debts(tenant, true).invoiceCount());
    }

    @Test
    void concurrentLegacyReplacementRequestsAreRejectedAndHistoricalDbConstraintRemains() throws Exception {
        var source = cancelledDraft();
        var request = replace(source, "Concurrent replacement");
        var start = new CyclicBarrier(2);
        var first = workers.submit(() -> { start.await(10, TimeUnit.SECONDS); return createStatus(request); });
        var second = workers.submit(() -> { start.await(10, TimeUnit.SECONDS); return createStatus(request); });
        var results = List.of(first.get(18, TimeUnit.SECONDS), second.get(18, TimeUnit.SECONDS)).stream().sorted().toList();
        assertEquals(List.of(409, 409), results);
        assertEquals(0L, count("SELECT COUNT(*) FROM invoices WHERE replaces_invoice_id = ?", source.id()));
        seedHistoricalDraft(request, owner);
        var duplicate = assertThrows(DuplicateKeyException.class, () -> jdbc.update("""
                INSERT INTO invoices (id, property_id, room_id, contract_id, tenant_user_id, billing_period,
                    status, total_amount, paid_amount, created_by)
                VALUES (?, ?, ?, ?, ?, ?, 'ISSUED', 100, 0, ?)
                """, UUID.randomUUID().toString(), propertyId, roomId, source.contractId(), source.tenantUserId(),
                source.billingPeriod(), owner.getName()));
        assertTrue(duplicate.getMessage().contains("uk_invoice_active_contract_period"));
    }

    @Test
    void rejectsAllPublishedStatesAndKeepsActivePeriodOccupied() {
        var source = cancelledDraft();
        var draft = seedHistoricalDraft(replace(source, "Replacement to issue"), owner);
        var issued = issueHistoricalFixture(id(draft), owner);
        assertBlocked(issued, source, InvoiceStatus.ISSUED);
        seedHistoricalManualPayment(id(draft), 50, "CASH", "historical-partial");
        assertBlocked(issued, source, InvoiceStatus.PARTIALLY_PAID);
        jdbc.update("UPDATE invoices SET due_date=? WHERE id=?", Invoice.businessDate().minusDays(1), draft.id());
        assertBlocked(issued, source, InvoiceStatus.OVERDUE);
        payments.apply(id(draft), payment(50), owner);
        assertBlocked(issued, source, InvoiceStatus.PAID);
    }

    @Test
    void requiresMatchingContractAndPeriodAndOwnerPermission() {
        var source = cancelledDraft();
        var tenantId = UUID.fromString(source.tenantUserId());
        var contractId = UUID.fromString(source.contractId());
        expectStatus(409, () -> invoices.create(request(UUID.randomUUID(), tenantId, source.billingPeriod(),
                id(source), "Foreign contract"), owner));
        expectStatus(409, () -> invoices.create(request(contractId, tenantId, "2026-12",
                id(source), "Foreign period"), owner));
        expectStatus(409, () -> invoices.create(request(contractId, tenantId, source.billingPeriod(),
                null, "Missing source"), owner));
        var replacement = replace(source, "Valid replacement");
        expectStatus(403, () -> invoices.create(replacement, auth(tenantId, "TENANT")));
        expectStatus(403, () -> invoices.create(replacement, auth(UUID.randomUUID(), "STAFF")));
        var saved = seedHistoricalDraft(replacement, owner);
        expectStatus(403, () -> invoices.issue(id(saved), auth(UUID.randomUUID(), "STAFF")));
        expectStatus(409, () -> invoices.create(replacement, owner));
    }

    @Test
    void failureAfterInvoiceInsertRollsBackReplacementAndLeavesSourceAvailable() {
        var source = cancelledDraft();
        String rejected = "reject-" + UUID.randomUUID();
        jdbc.execute("ALTER TABLE invoice_lines ADD CONSTRAINT replacement_test_rollback CHECK (description <> '" + rejected + "')");
        try {
            assertThrows(DataIntegrityViolationException.class,
                    () -> seedHistoricalDraft(replace(source, rejected), owner));
            assertEquals(0L, count("SELECT COUNT(*) FROM invoices WHERE replaces_invoice_id = ?", source.id()));
            assertEquals(source, invoices.findById(id(source), owner));
            assertEquals(source.id(), seedHistoricalDraft(replace(source, "Retried"), owner).replacesInvoiceId());
        } finally {
            jdbc.execute("ALTER TABLE invoice_lines DROP CHECK replacement_test_rollback");
        }
    }

    private void assertBlocked(InvoiceResponse invoice, InvoiceResponse cancelled, InvoiceStatus expectedStatus) {
        assertEquals(expectedStatus, invoices.findById(id(invoice), owner).status());
        expectStatus(409, () -> invoices.create(replace(invoice, "Cannot replace active invoice"), owner));
        expectStatus(409, () -> invoices.create(replace(cancelled, "Cannot reuse old source"), owner));
        expectStatus(409, () -> invoices.cancel(id(invoice), "Cannot cancel active invoice", owner));
    }

    private InvoiceResponse cancelledDraft() {
        var invoice = seedHistoricalDraft(request(UUID.randomUUID(), UUID.randomUUID(), "2026-11", null, "Original"), owner);
        return invoices.cancel(id(invoice), "Incorrect draft", owner);
    }

    private InvoiceRequest replace(InvoiceResponse source, String description) {
        return request(UUID.fromString(source.contractId()), UUID.fromString(source.tenantUserId()),
                source.billingPeriod(), id(source), description);
    }

    private InvoiceRequest request(UUID contract, UUID tenant, String period, UUID replaces, String description) {
        return new InvoiceRequest(UUID.fromString(propertyId), UUID.fromString(roomId), contract, tenant,
                period, replaces, List.of(new InvoiceLineRequest(InvoiceLineType.RENT, description, BigDecimal.ONE, 100L)));
    }

    private ManualInvoicePaymentService.Request payment(long amount) {
        return new ManualInvoicePaymentService.Request(amount, ManualInvoicePaymentService.Method.CASH,
                UUID.randomUUID().toString(), UUID.randomUUID());
    }

    private int createStatus(InvoiceRequest request) {
        try {
            invoices.create(request, owner);
            return 201;
        } catch (ResponseStatusException ex) {
            return ex.getStatusCode().value();
        }
    }

    private static Authentication auth(UUID id, String role) {
        return new UsernamePasswordAuthenticationToken(id.toString(), null, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }
    private static UUID id(InvoiceResponse invoice) { return UUID.fromString(invoice.id()); }
    private static void expectStatus(int status, Runnable action) {
        assertEquals(status, assertThrows(ResponseStatusException.class, action::run).getStatusCode().value());
    }
}
