package com.rental.billing;

import com.rental.billing.dto.InvoiceLineRequest;
import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.entity.InvoiceLineType;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

class InvoiceMySqlIT extends MySqlIntegrationTestSupport {

    @Test
    void concurrentDuplicateInvoiceCreatesOnlyOneInvoiceAndLine() throws Exception {
        InvoiceRequest request = invoiceRequest("Integration test rent");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        Future<Integer> first = workers.submit(() -> createStatus(request, ready, start));
        Future<Integer> second = workers.submit(() -> createStatus(request, ready, start));

        try {
            awaitSignal(ready);
        } finally {
            start.countDown();
        }

        List<Integer> results = new ArrayList<>(List.of(
                first.get(15, TimeUnit.SECONDS),
                second.get(15, TimeUnit.SECONDS)));
        results.sort(Integer::compareTo);

        assertEquals(List.of(201, 409), results);
        assertEquals(1L, count(
                "SELECT COUNT(*) FROM invoices WHERE property_id = ?", propertyId));
        assertEquals(1L, count("""
                SELECT COUNT(*) FROM invoice_lines l
                JOIN invoices i ON i.id = l.invoice_id
                WHERE i.property_id = ?
                """, propertyId));
    }

    @Test
    void mysqlCheckFailureRollsBackInvoiceAndAllLines() {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String constraint = "billing_it_reject_" + suffix;
        String rejectedDescription = "billing-it-" + suffix;

        // The guard allows only the dedicated local test schema. This temporary
        // MySQL CHECK causes a real database failure after the invoice is flushed.
        jdbc.execute("ALTER TABLE invoice_lines ADD CONSTRAINT " + constraint
                + " CHECK (description <> '" + rejectedDescription + "')");
        try {
            DataIntegrityViolationException exception = assertThrows(
                    DataIntegrityViolationException.class,
                    () -> invoices.create(invoiceRequest(rejectedDescription), owner));

            StringBuilder causes = new StringBuilder();
            for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
                causes.append(cause.getMessage()).append('\n');
            }
            assertTrue(causes.toString().contains(constraint),
                    "Expected the deliberate MySQL CHECK violation");
            assertEquals(0L, count(
                    "SELECT COUNT(*) FROM invoices WHERE property_id = ?", propertyId));
            assertEquals(0L, count(
                    "SELECT COUNT(*) FROM invoice_lines WHERE description = ?",
                    rejectedDescription));
        } finally {
            jdbc.execute("ALTER TABLE invoice_lines DROP CHECK " + constraint);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.rental.billing.repository.InvoiceRepository invoiceRows;
    @org.springframework.beans.factory.annotation.Autowired
    private com.rental.billing.service.ManualInvoicePaymentService payments;

    @Test
    void cancellationIsImmutableAndBlocksReplacementIssueAndPayment() {
        var request = invoiceRequest("Retained line");
        var draft = invoices.create(request, owner);
        UUID id = UUID.fromString(draft.id());
        var cancelled = invoices.cancel(id, "  Incorrect draft  ", owner);
        assertEquals(com.rental.billing.entity.InvoiceStatus.CANCELLED, cancelled.status());
        assertEquals("Incorrect draft", cancelled.cancellationReason());
        assertEquals(owner.getName(), cancelled.cancelledBy());
        assertNotNull(cancelled.cancelledAt());
        assertEquals(draft.lines(), cancelled.lines());
        assertEquals(0L, cancelled.outstandingAmount());
        assertEquals(cancelled, invoices.cancel(id, "Incorrect draft", owner));
        assertEquals(409, status(() -> invoices.cancel(id, "Changed reason", owner)));
        assertEquals(409, status(() -> invoices.create(request, owner)));
        assertEquals(409, status(() -> invoices.issue(id, owner)));
        assertEquals(409, status(() -> payments.apply(id, payment(100L), owner)));
        assertEquals(0L, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id = ?", draft.id()));
    }

    @Test
    void concurrentIssueAndCancelPermitExactlyOneTransition() throws Exception {
        UUID id = UUID.fromString(invoices.create(invoiceRequest("Race"), owner).id());
        var start = new java.util.concurrent.CyclicBarrier(2);
        var issue = workers.submit(() -> {
            start.await(10, TimeUnit.SECONDS);
            return status(() -> invoices.issue(id, owner));
        });
        var cancel = workers.submit(() -> {
            start.await(10, TimeUnit.SECONDS);
            return status(() -> invoices.cancel(id, "Race", owner));
        });
        int issued = issue.get(15, TimeUnit.SECONDS);
        int cancelled = cancel.get(15, TimeUnit.SECONDS);
        assertTrue((issued == 200 && cancelled == 409) || (issued == 409 && cancelled == 200));
        var saved = invoices.findById(id, owner);
        assertEquals(issued == 200 ? "ISSUED" : "CANCELLED", saved.status().name());
        assertEquals(1, saved.lines().size());
        if (issued == 200) {
            assertEquals(saved.issueDate().plusDays(5), saved.dueDate());
        } else {
            assertNull(saved.dueDate());
        }
    }

    @Test
    void issuesAnExistingDraftUsingTheActualIssueDateAndKeepsItOnRetry() {
        var draft = invoices.create(invoiceRequest("Existing draft"), owner);
        assertNull(draft.issueDate());
        assertNull(draft.dueDate());
        assertNull(jdbc.queryForObject("SELECT due_date FROM invoices WHERE id = ?", LocalDate.class, draft.id()));
        jdbc.update("UPDATE invoices SET created_at = ?, due_date = ? WHERE id = ?",
                LocalDate.of(2026, 10, 1).atStartOfDay(), LocalDate.of(2026, 10, 6), draft.id());

        UUID id = UUID.fromString(draft.id());
        assertNull(invoices.findById(id, owner).dueDate());
        var issued = invoices.issue(id, owner);
        assertEquals(issued.issueDate().plusDays(5), issued.dueDate());
        assertEquals(409, status(() -> invoices.issue(id, owner)));
        assertEquals(issued.dueDate(), invoices.findById(id, owner).dueDate());
    }

    @Test
    void historicalInvoiceKeepsItsStoredDueDateAndLedger() {
        UUID id = UUID.fromString(invoices.create(invoiceRequest("Historical invoice"), owner).id());
        var issued = invoices.issue(id, owner);
        seedHistoricalManualPayment(id, 40L, "CASH", "historical-receipt");
        LocalDate historicalDue = issued.issueDate().minusDays(1);
        jdbc.update("UPDATE invoices SET due_date = ? WHERE id = ?", historicalDue, id.toString());

        var historical = invoices.findById(id, owner);
        assertEquals("OVERDUE", historical.status().name());
        assertEquals(historicalDue, historical.dueDate());
        assertEquals(issued.issueDate(), historical.issueDate());
        assertEquals(issued.lines(), historical.lines());
        assertEquals(issued.totalAmount(), historical.totalAmount());
        assertEquals(40L, historical.paidAmount());
        assertEquals(409, status(() -> invoices.issue(id, owner)));
        assertEquals(historicalDue, invoices.findById(id, owner).dueDate());
        assertEquals(40L, count("SELECT SUM(amount) FROM payment_applications WHERE invoice_id = ?", id.toString()));
    }

    @Test
    void overdueStatusDoesNotMoveBalanceOrCreateLedgerEntries() {
        assertEquals(LocalDate.of(2026, 12, 4), com.rental.billing.entity.Invoice.businessDate(
                java.time.Instant.parse("2026-12-04T16:59:59Z")));
        assertEquals(LocalDate.of(2026, 12, 5), com.rental.billing.entity.Invoice.businessDate(
                java.time.Instant.parse("2026-12-04T17:00:00Z")));
        var due = com.rental.billing.entity.Invoice.businessDate().minusDays(1);
        var invoice = new com.rental.billing.entity.Invoice(propertyId, roomId,
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), "2026-11", 100L, owner.getName());
        assertEquals("DRAFT", invoice.statusOn(due.plusDays(1)).name());
        invoice.issue(due.minusDays(5));
        assertEquals("ISSUED", invoice.statusOn(due).name());
        assertEquals("OVERDUE", invoice.statusOn(due.plusDays(1)).name());
        invoiceRows.saveAndFlush(invoice);

        UUID id = UUID.fromString(invoice.getId());
        assertEquals(100L, invoices.findById(id, owner).outstandingAmount());
        assertEquals(0L, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id = ?", invoice.getId()));
        assertEquals(409, status(() -> payments.apply(id, payment(40L), owner)));
        assertEquals(100L, invoices.findById(id, owner).outstandingAmount());
        assertEquals(0L, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id = ?", invoice.getId()));
        seedHistoricalManualPayment(id, 40L, "CASH", "historical-receipt");
        var partial = invoices.findById(id, owner);
        assertEquals("OVERDUE", partial.status().name());
        assertEquals(40L, partial.paidAmount());
        assertEquals(60L, partial.outstandingAmount());
        var paid = payments.apply(id, payment(60L), owner);
        assertEquals("PAID", paid.status().name());
        assertEquals(0L, paid.outstandingAmount());
        assertEquals(100L, count("SELECT SUM(amount) FROM payment_applications WHERE invoice_id = ?", invoice.getId()));
    }

    private com.rental.billing.service.ManualInvoicePaymentService.Request payment(long amount) {
        return new com.rental.billing.service.ManualInvoicePaymentService.Request(amount,
                com.rental.billing.service.ManualInvoicePaymentService.Method.CASH,
                UUID.randomUUID().toString(), UUID.randomUUID());
    }

    private int status(Runnable action) {
        try {
            action.run();
            return 200;
        } catch (ResponseStatusException exception) {
            return exception.getStatusCode().value();
        }
    }

    private int createStatus(
            InvoiceRequest request, CountDownLatch ready, CountDownLatch start) {
        ready.countDown();
        awaitSignal(start);
        try {
            invoices.create(request, owner);
            return 201;
        } catch (ResponseStatusException exception) {
            return exception.getStatusCode().value();
        }
    }

    private InvoiceRequest invoiceRequest(String description) {
        return new InvoiceRequest(
                UUID.fromString(propertyId), UUID.fromString(roomId),
                UUID.randomUUID(), UUID.randomUUID(), "2026-11",
                List.of(new InvoiceLineRequest(
                        InvoiceLineType.RENT, description,
                        BigDecimal.ONE, 2500000L)));
    }
}
