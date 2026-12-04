package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import com.rental.billing.controller.PaymentExtensionController;
import com.rental.billing.dto.InvoiceLineRequest;
import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.entity.Invoice;
import com.rental.billing.entity.InvoiceLineType;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.service.ManualInvoicePaymentService;
import com.rental.billing.service.PaymentExtensionService;
import com.rental.billing.service.PaymentExtensionService.Decision;
import com.rental.billing.service.PaymentExtensionService.Status;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class PaymentExtensionMySqlIT extends MySqlIntegrationTestSupport {
    @Autowired PaymentExtensionService extensions;
    @Autowired ManualInvoicePaymentService payments;
    @Autowired PaymentExtensionController controller;
    private final Authentication tenant = auth("TENANT");
    private final LocalDate future = Invoice.businessDate().plusDays(30);

    @Test
    void tenantScopeValidationAndHistory() {
        UUID id = id(draft());
        var foreign = auth("TENANT");
        assertStatus(403, () -> extensions.request(id, "Reason", future, foreign));
        assertStatus(403, () -> extensions.history(id, foreign));
        assertStatus(409, () -> request(id));
        var issued = invoices.issue(id, owner);
        assertStatus(400, () -> extensions.request(id, " ", future, tenant));
        assertStatus(400, () -> extensions.request(id, "x".repeat(501), future, tenant));
        assertStatus(400, () -> extensions.request(id, "Reason", null, tenant));
        assertStatus(400, () -> extensions.request(id, "Reason", issued.dueDate(), tenant));
        assertStatus(400, () -> extensions.request(id, "Reason", Invoice.businessDate().minusDays(1), tenant));
        var row = request(id);
        assertEquals(Status.PENDING, row.status());
        assertEquals(issued.dueDate(), row.dueDateBeforeRequest());
        assertEquals(issued.dueDate(), invoices.findById(id, owner).dueDate());
        assertStatus(409, () -> request(id));
        assertEquals(List.of(row), extensions.history(id, tenant));
        assertEquals(List.of(row), extensions.history(id, owner));
        assertStatus(403, () -> extensions.history(id, auth("STAFF")));
        for (Decision decision : Decision.values()) {
            assertStatus(403, () -> extensions.review(id, row.id(), decision, "Reason", auth("STAFF")));
        }
        pay(id);
        assertStatus(409, () -> request(id));
        var closed = extensions.history(id, tenant).getFirst();
        assertEquals(Status.CLOSED_PAID, closed.status());
        assertNull(closed.reviewedBy());
        assertNotNull(closed.reviewedAt());
        assertEquals("INVOICE_PAID", closed.reviewReason());
        assertStatus(409, () -> extensions.review(id, row.id(), Decision.APPROVED, "Too late", owner));

        UUID cancelled = id(draft());
        invoices.cancel(cancelled, "Cancelled draft", owner);
        assertStatus(409, () -> request(cancelled));
    }

    @Test
    void reviewPreservesOriginalDueDateAndFinancialData() {
        var issued = issue();
        UUID id = id(issued);
        var first = request(id);
        var rejected = extensions.review(id, first.id(), Decision.REJECTED, "Insufficient reason", owner);
        assertEquals(Status.REJECTED, rejected.status());
        assertEquals(issued.dueDate(), invoices.findById(id, owner).dueDate());
        var second = request(id);
        var approved = extensions.review(id, second.id(), Decision.APPROVED, "Agreed", owner);
        assertEquals(approved, extensions.review(id, second.id(), Decision.APPROVED, "Agreed", owner));
        assertStatus(409, () -> extensions.review(id, second.id(), Decision.REJECTED, "Agreed", owner));
        assertStatus(409, () -> extensions.review(id, second.id(), Decision.APPROVED, "Changed", owner));
        assertStatus(404, () -> extensions.review(id, UUID.randomUUID(), Decision.APPROVED, "Agreed", owner));
        var saved = invoices.findById(id, owner);
        assertEquals(future, saved.dueDate());
        assertEquals(issued.dueDate(), saved.originalDueDate());
        assertEquals(issued.issueDate(), saved.issueDate());
        assertEquals(issued.lines(), saved.lines());
        assertEquals(issued.totalAmount(), saved.totalAmount());
        assertEquals(issued.paidAmount(), saved.paidAmount());
        assertEquals(issued.outstandingAmount(), saved.outstandingAmount());
        assertEquals(0, ledgerCount(id));
        assertEquals(2, extensions.history(id, tenant).size());
        assertEquals(issued.dueDate(), extensions.history(id, tenant).getLast().dueDateBeforeRequest());
    }

    @Test
    void concurrentRequestsAndDatabaseConstraintAllowOnlyOnePending() throws Exception {
        UUID id = id(issue());
        assertEquals(List.of(200, 409), race(() -> request(id), () -> request(id)));
        assertEquals(1, extensions.history(id, owner).size());
        assertThrows(DuplicateKeyException.class, () -> jdbc.update("""
                INSERT INTO invoice_payment_extensions
                    (id, invoice_id, tenant_user_id, reason, requested_due_date, due_date_before_request, status, created_at)
                SELECT ?, invoice_id, tenant_user_id, reason, requested_due_date, due_date_before_request, status, created_at
                FROM invoice_payment_extensions WHERE invoice_id = ?
                """, UUID.randomUUID().toString(), id.toString()));
    }

    @Test
    void concurrentDecisionsHaveOneWinner() throws Exception {
        UUID id = id(issue());
        UUID requestId = request(id).id();
        assertEquals(List.of(200, 409), race(
                () -> extensions.review(id, requestId, Decision.APPROVED, "Agreed", owner),
                () -> extensions.review(id, requestId, Decision.REJECTED, "Declined", owner)));
        var saved = extensions.history(id, owner).getFirst();
        assertTrue(saved.status() == Status.APPROVED || saved.status() == Status.REJECTED);
        assertEquals(saved.status() == Status.APPROVED ? future : saved.dueDateBeforeRequest(),
                invoices.findById(id, owner).dueDate());
    }

    @Test
    void fullPaymentAndApprovalAreSerialized() throws Exception {
        var issued = issue();
        UUID id = id(issued);
        UUID requestId = request(id).id();
        var codes = race(() -> pay(id),
                () -> extensions.review(id, requestId, Decision.APPROVED, "Agreed", owner));
        assertEquals(200, codes.getFirst());
        var invoice = invoices.findById(id, owner);
        var row = extensions.history(id, owner).getFirst();
        assertEquals(InvoiceStatus.PAID, invoice.status());
        assertEquals(1, ledgerCount(id));
        assertEquals(0L, invoice.outstandingAmount());
        assertEquals(issued.originalDueDate(), invoice.originalDueDate());
        if (codes.getLast() == 200) {
            assertEquals(Status.APPROVED, row.status());
            assertEquals(future, invoice.dueDate());
        } else {
            assertEquals(409, codes.getLast());
            assertEquals(Status.CLOSED_PAID, row.status());
            assertEquals(issued.dueDate(), invoice.dueDate());
        }
    }

    @Test
    void usesEffectiveDeadlineAndRevalidatesExpiredProposal() {
        UUID id = id(issue());
        var expired = Invoice.businessDate().minusDays(2);
        jdbc.update("UPDATE invoices SET due_date=?, original_due_date=?, status='OVERDUE' WHERE id=?",
                expired, expired, id.toString());
        var first = request(id);
        assertEquals(InvoiceStatus.OVERDUE, invoices.findById(id, owner).status());
        jdbc.update("UPDATE invoice_payment_extensions SET requested_due_date=? WHERE id=?",
                expired.plusDays(1), first.id().toString());
        assertStatus(409, () -> extensions.review(id, first.id(), Decision.APPROVED, "Expired", owner));
        extensions.review(id, first.id(), Decision.REJECTED, "Expired", owner);
        assertEquals(InvoiceStatus.OVERDUE, invoices.findById(id, owner).status());
        assertEquals(expired, invoices.findById(id, owner).dueDate());
        var second = request(id);
        extensions.review(id, second.id(), Decision.APPROVED, "Agreed", owner);
        assertEquals(InvoiceStatus.ISSUED, invoices.findById(id, owner).status());
        assertEquals(expired, invoices.findById(id, owner).originalDueDate());
        assertEquals(future, invoices.findById(id, owner).dueDate());
    }

    @Test
    void requestHttpPayloadCannotChangeFinancialFields() throws Exception {
        var invoice = issue();
        UUID id = id(invoice);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String route = "/api/invoices/" + id + "/payment-extensions";
        mvc.perform(post(route).principal(tenant).contentType("application/json")
                .content("{\"requestedDueDate\":\"" + future + "\"}")).andExpect(status().isBadRequest());
        mvc.perform(post(route).principal(tenant).contentType("application/json")
                .content("""
                        {"requestedDueDate":"%s","reason":"Request","paidAmount":55,"outstandingAmount":0,
                        "totalAmount":1,"dueDate":"2025-01-01","status":"APPROVED","lines":[]}
                        """.formatted(future))).andExpect(status().isCreated());
        assertEquals(invoice, invoices.findById(id, owner));
        assertEquals(Status.PENDING, extensions.history(id, tenant).getFirst().status());
        assertEquals(0, ledgerCount(id));
    }

    private InvoiceResponse draft() {
        return invoices.create(new InvoiceRequest(UUID.fromString(propertyId), UUID.fromString(roomId),
                UUID.randomUUID(), UUID.fromString(tenant.getName()), "2026-11",
                List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "Rent", BigDecimal.ONE, 100L))), owner);
    }

    private InvoiceResponse issue() { return invoices.issue(id(draft()), owner); }
    private UUID id(InvoiceResponse invoice) { return UUID.fromString(invoice.id()); }
    private PaymentExtensionService.Extension request(UUID id) { return extensions.request(id, "Reason", future, tenant); }
    private void pay(UUID id) {
        payments.apply(id, new ManualInvoicePaymentService.Request(100L, ManualInvoicePaymentService.Method.CASH,
                UUID.randomUUID().toString(), UUID.randomUUID()), owner);
    }
    private long ledgerCount(UUID id) {
        return count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id = ?", id.toString());
    }
    private static Authentication auth(String role) {
        return new UsernamePasswordAuthenticationToken(UUID.randomUUID().toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }
    private static void assertStatus(int code, Runnable action) { assertEquals(code, result(action)); }
    private static int result(Runnable action) {
        try {
            action.run();
            return 200;
        } catch (ResponseStatusException ex) {
            return ex.getStatusCode().value();
        }
    }
    private List<Integer> race(Runnable a, Runnable b) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        var first = workers.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return result(a); });
        var second = workers.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return result(b); });
        return List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)).stream().sorted().toList();
    }
}
