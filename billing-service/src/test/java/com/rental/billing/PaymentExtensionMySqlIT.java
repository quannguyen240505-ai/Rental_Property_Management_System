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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
    private final LocalDate future = Invoice.businessDate().plusDays(10);
    private UUID otherPropertyInvoiceId;

    @org.junit.jupiter.api.AfterEach
    void cleanupOtherPropertyFixture() {
        if (otherPropertyInvoiceId == null || jdbc == null) return;
        deleteInvoiceNotifications(otherPropertyInvoiceId);
        jdbc.update("DELETE FROM invoice_payment_extensions WHERE invoice_id=?", otherPropertyInvoiceId.toString());
        jdbc.update("DELETE FROM invoice_lines WHERE invoice_id=?", otherPropertyInvoiceId.toString());
        jdbc.update("DELETE FROM invoices WHERE id=?", otherPropertyInvoiceId.toString());
    }

    @Test
    void tenantScopeValidationAndHistory() {
        UUID id = id(draft());
        var foreign = auth("TENANT");
        assertStatus(403, () -> extensions.request(id, "Reason", future, foreign));
        assertStatus(403, () -> extensions.history(id, foreign));
        assertStatus(409, () -> request(id));
        var issued = issueHistoricalFixture(id, owner);
        assertStatus(400, () -> extensions.request(id, " ", future, tenant));
        assertStatus(400, () -> extensions.request(id, "x".repeat(501), future, tenant));
        assertStatus(400, () -> extensions.request(id, "Reason", null, tenant));
        assertStatus(400, () -> extensions.request(id, "Reason", issued.dueDate(), tenant));
        assertStatus(400, () -> extensions.request(id, "Reason", Invoice.businessDate().minusDays(1), tenant));
        var row = request(id);
        assertEquals(Status.PENDING, row.status());
        var event = extensionEvent(id, "INVOICE_EXTENSION_REQUESTED");
        assertEquals(owner.getName(), event.get("recipientUserId").asString());
        assertEquals(row.createdAt().toString(), event.get("occurredAt").asString());
        assertEquals(row.id().toString(), event.at("/payload/extensionRequestId").asString());
        assertEquals("PENDING", event.at("/payload/status").asString());
        assertEquals(row.dueDateBeforeRequest().toString(), event.at("/payload/effectiveDueDate").asString());
        assertTrue(event.at("/payload/resolvedAt").isNull());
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
        assertEquals(0, extensions.details(id, tenant).approvedCount());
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
        assertEquals(rejected, extensions.review(id, first.id(), Decision.REJECTED, "Insufficient reason", owner));
        var event = extensionEvent(id, "INVOICE_EXTENSION_RESOLVED");
        assertEquals(rejected.tenantUserId().toString(), event.get("recipientUserId").asString());
        assertEquals(rejected.reviewedAt().toString(), event.at("/payload/resolvedAt").asString());
        assertEquals("REJECTED", event.at("/payload/status").asString());
        assertEquals(issued.dueDate().toString(), event.at("/payload/effectiveDueDate").asString());
        assertEquals(1, notificationCount(id, "INVOICE_EXTENSION_RESOLVED"));
        assertEquals(2, extensions.details(id, tenant).remainingApprovals());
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
    void twoApprovalsReachTheQuotaAndTheOriginalFifteenDayBoundary() throws Exception {
        var issued = issue();
        UUID id = id(issued);
        LocalDate original = issued.originalDueDate();
        var first = extensions.request(id, "First", original.plusDays(5), tenant);
        extensions.review(id, first.id(), Decision.APPROVED, "First accepted", owner);
        var limits = extensions.details(id, tenant);
        assertEquals(1, limits.approvedCount());
        assertEquals(1, limits.remainingApprovals());
        assertEquals(original.plusDays(15), limits.maxDueDate());
        assertEquals(original.plusDays(6), limits.earliestRequestedDueDate());
        assertReason("EXTENSION_MAX_DUE_DATE_EXCEEDED", () ->
                extensions.request(id, "Beyond original limit", original.plusDays(16), tenant));
        var second = extensions.request(id, "Second", original.plusDays(15), tenant);
        Runnable approve = () -> extensions.review(id, second.id(), Decision.APPROVED, "Second accepted", owner);
        assertEquals(List.of(200, 200), race(approve, approve));
        assertEquals(2, extensions.details(id, tenant).approvedCount());
        assertEquals(0, extensions.details(id, tenant).remainingApprovals());
        assertEquals(original.plusDays(15), invoices.findById(id, owner).dueDate());
        assertReason("EXTENSION_APPROVAL_LIMIT_REACHED", () ->
                extensions.request(id, "Third", original.plusDays(16), tenant));
        assertEquals(2, extensions.history(id, tenant).size());
    }

    @Test
    void approvalRechecksHistoricPendingDateAndQuotaWithoutChangingHistory() {
        var issued = issue();
        UUID id = id(issued);
        LocalDate original = issued.originalDueDate();
        var pending = request(id);
        jdbc.update("UPDATE invoice_payment_extensions SET requested_due_date=? WHERE id=?",
                original.plusDays(16), pending.id().toString());
        assertReason("EXTENSION_MAX_DUE_DATE_EXCEEDED", () ->
                extensions.review(id, pending.id(), Decision.APPROVED, "Would exceed limit", owner));
        // Simulate imported pre-rule approvals and leave their timestamps and amounts intact.
        for (int i = 0; i < 3; i++) {
            jdbc.update("""
                    INSERT INTO invoice_payment_extensions
                      (id, invoice_id, tenant_user_id, reason, requested_due_date, due_date_before_request,
                       status, created_at, reviewed_at, reviewed_by, review_reason)
                    VALUES (?, ?, ?, 'Legacy', ?, ?, 'APPROVED', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), ?, 'Legacy')
                    """, UUID.randomUUID().toString(), id.toString(), tenant.getName(),
                    original.plusDays(16 + i), original, owner.getName());
        }
        assertReason("EXTENSION_APPROVAL_LIMIT_REACHED", () ->
                extensions.review(id, pending.id(), Decision.APPROVED, "No quota", owner));
        extensions.review(id, pending.id(), Decision.REJECTED, "Cannot approve", owner);
        jdbc.update("UPDATE invoices SET due_date=? WHERE id=?", original.plusDays(18), id.toString());
        var before = extensions.details(id, tenant);
        assertReason("EXTENSION_APPROVAL_LIMIT_REACHED", () ->
                extensions.request(id, "No quota", original.plusDays(19), tenant));
        assertEquals(3, before.approvedCount());
        assertEquals(original.plusDays(18), before.effectiveDueDate());
        assertEquals(original, before.originalDueDate());
        assertEquals(before, extensions.details(id, tenant));
    }

    @Test
    void missingOriginalDeadlineDoesNotInventLimitOrAllowApproval() {
        var issued = issue();
        UUID id = id(issued);
        var pending = request(id);
        jdbc.update("UPDATE invoices SET original_due_date=NULL WHERE id=?", id.toString());
        var before = extensions.details(id, tenant);
        assertNull(before.originalDueDate());
        assertNull(before.maxDueDate());
        assertEquals(issued.dueDate(), before.effectiveDueDate());
        assertReason("EXTENSION_INITIAL_DUE_DATE_MISSING", () -> request(id));
        assertReason("EXTENSION_INITIAL_DUE_DATE_MISSING", () ->
                extensions.review(id, pending.id(), Decision.APPROVED, "Would invent a deadline", owner));
        assertEquals(before, extensions.details(id, tenant));
        extensions.review(id, pending.id(), Decision.REJECTED, "Legacy review", owner);
        var event = extensionEvent(id, "INVOICE_EXTENSION_RESOLVED");
        assertTrue(event.at("/payload/originalDueDate").isNull());
        assertEquals("REJECTED", event.at("/payload/status").asString());
        assertEquals(issued.dueDate().toString(), event.at("/payload/effectiveDueDate").asString());
    }

    @Test
    void unavailableOwnerLookupRollsBackThePendingRequest() {
        var id = id(issue());
        var status = com.rental.billing.config.BillingOwnerLookup.Status.CONFLICT;
        org.mockito.Mockito.when(ownerLookup.lookup()).thenReturn(
                new com.rental.billing.config.BillingOwnerLookup.Result(status, null));
        assertStatus(503, () -> request(id));
        assertTrue(extensions.history(id, tenant).isEmpty());
        assertEquals(0, notificationCount(id, "INVOICE_EXTENSION_REQUESTED"));
    }

    @Test
    void approvalRollsBackWhenInvoiceWriteFails() {
        var invoice = issue();
        UUID id = id(invoice);
        var pending = request(id);
        jdbc.execute("""
                CREATE TRIGGER soa11d4_reject_due BEFORE UPDATE ON invoices FOR EACH ROW
                BEGIN
                    IF NEW.id = '%s' AND NEW.due_date <> OLD.due_date THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'SOA11D4_DUE_FAILURE';
                    END IF;
                END
                """.formatted(id));
        try {
            assertThrows(RuntimeException.class, () -> extensions.review(id, pending.id(), Decision.APPROVED, "Agreed", owner));
            assertEquals(pending, extensions.history(id, tenant).getFirst());
            assertEquals(invoice.dueDate(), invoices.findById(id, owner).dueDate());
        } finally {
            jdbc.execute("DROP TRIGGER soa11d4_reject_due");
        }
        assertEquals(Status.APPROVED, extensions.review(id, pending.id(), Decision.APPROVED, "Agreed", owner).status());
    }

    @Test
    void businessOwnerCanReviewExtensionsAcrossProperties() {
        var otherPropertyInvoice = seedHistoricalDraft(new InvoiceRequest(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.fromString(tenant.getName()), "2026-12",
                List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "Other property", BigDecimal.ONE, 100L))), owner);
        UUID id = id(issueHistoricalFixture(id(otherPropertyInvoice), owner));
        otherPropertyInvoiceId = id;
        var pending = request(id);
        assertEquals(Status.APPROVED, extensions.review(id, pending.id(), Decision.APPROVED, "Agreed", owner).status());
        assertEquals(pending.id(), extensions.history(id, owner).getFirst().id());
        assertEquals(pending.id(), extensions.details(id, owner).history().getFirst().id());
        assertStatus(403, () -> extensions.details(id, auth("CUSTOMER")));
        assertStatus(403, () -> extensions.details(id, auth("TENANT")));
        assertEquals(pending.id(), extensions.details(id, tenant).history().getFirst().id());
    }

    @ParameterizedTest
    @CsvSource({"2027-01-30,2027-02-14", "2027-12-24,2028-01-08", "2028-02-20,2028-03-06"})
    void fifteenCalendarDaysAcrossBoundaries(LocalDate original, LocalDate max) {
        UUID id = id(issue());
        jdbc.update("UPDATE invoices SET due_date=?, original_due_date=? WHERE id=?", original, original, id.toString());
        assertEquals(max, extensions.details(id, tenant).maxDueDate());
        var pending = extensions.request(id, "Boundary", max, tenant);
        assertEquals(Status.APPROVED, extensions.review(id, pending.id(), Decision.APPROVED, "Agreed", owner).status());
        assertEquals(max, invoices.findById(id, owner).dueDate());
        assertEquals(original, invoices.findById(id, owner).originalDueDate());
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
        return seedHistoricalDraft(new InvoiceRequest(UUID.fromString(propertyId), UUID.fromString(roomId),
                UUID.randomUUID(), UUID.fromString(tenant.getName()), "2026-11",
                List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "Rent", BigDecimal.ONE, 100L))), owner);
    }

    private InvoiceResponse issue() { return issueHistoricalFixture(id(draft()), owner); }
    private UUID id(InvoiceResponse invoice) { return UUID.fromString(invoice.id()); }
    private tools.jackson.databind.JsonNode extensionEvent(UUID invoiceId, String type) {
        return tools.jackson.databind.json.JsonMapper.builder().build().readTree(jdbc.queryForObject("""
                SELECT body FROM billing_notification_outbox
                WHERE JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4), '$.entityId')) = ?
                  AND JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4), '$.eventType')) = ?
                """, byte[].class, invoiceId.toString(), type));
    }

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
    private static void assertReason(String reason, Runnable action) {
        assertEquals(reason, assertThrows(ResponseStatusException.class, action::run).getReason());
    }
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
