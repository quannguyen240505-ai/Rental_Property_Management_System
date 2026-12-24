package com.rental.billing;

import static com.rental.billing.service.InvoicePaymentReservationService.Status.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import com.rental.billing.dto.InvoiceLineRequest;
import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.entity.InvoiceLineType;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.repository.InvoiceRepository;
import com.rental.billing.service.InvoicePaymentReservationService;
import com.rental.billing.service.ManualInvoicePaymentService;
import com.rental.billing.service.OnlineInvoicePaymentService;
import com.rental.billing.service.OnlineInvoicePaymentService.PaymentSucceeded;
import com.rental.billing.service.PaymentExtensionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;

class OnlineInvoicePaymentMySqlIT extends MySqlIntegrationTestSupport {
    @Autowired OnlineInvoicePaymentService online;
    @Autowired InvoicePaymentReservationService reservations;
    @Autowired ManualInvoicePaymentService manual;
    @Autowired PaymentExtensionService extensions;
    @Autowired InvoiceRepository invoiceRepository;

    private final Set<UUID> eventIds = new HashSet<>();
    private final Set<UUID> transactionIds = new HashSet<>();
    private UUID invoice;
    private UUID tenant;

    @BeforeEach
    void issueFixture() {
        tenant = UUID.randomUUID();
        invoice = createIssuedInvoice();
    }

    @AfterEach
    void cleanupOnlineRows() {
        for (UUID event : eventIds) {
            jdbc.update("DELETE FROM billing_online_payment_reconciliation WHERE event_id=?", event.toString());
            jdbc.update("DELETE FROM billing_online_payment_events WHERE event_id=?", event.toString());
        }
        for (UUID tx : transactionIds) jdbc.update(
                "DELETE FROM billing_online_payment_decisions WHERE payment_transaction_id=?", tx.toString());
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.rental.billing.notification.FinanceNotifications notifications;

    @Test
    void appliesExactPaymentAndReplaysDurableAckWithoutChangingInvoiceHistory() {
        var tenantAuth = new UsernamePasswordAuthenticationToken(tenant.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_TENANT")));
        var original = invoices.findById(invoice, owner);
        var approved = extensions.request(invoice, "fixture extension", original.dueDate().plusDays(1), tenantAuth);
        extensions.review(invoice, approved.id(), PaymentExtensionService.Decision.APPROVED, "fixture approval", owner);
        var before = invoices.findById(invoice, owner);
        var pending = extensions.request(invoice, "second fixture", before.dueDate().plusDays(1), tenantAuth);
        var linesBefore = jdbc.queryForList("SELECT * FROM invoice_lines WHERE invoice_id=? ORDER BY id", invoice.toString());
        var event = prepared(invoice, 1000);

        var ack = online.applyVerified(event).ack();
        assertNotNull(ack);
        assertEquals(event.eventId(), ack.eventId());
        assertEquals(event.paymentTransactionId(), ack.paymentTransactionId());
        assertEquals(event.reservationId(), ack.reservationId());
        assertEquals(1000, ack.appliedAmount());
        assertNotNull(ack.appliedAt());
        assertEquals(ack, online.applyVerified(event).ack());
        var restarted = new OnlineInvoicePaymentService(invoiceRepository, reservations, new JdbcTemplate(dataSource), notifications);
        assertEquals(ack, restarted.findAck(event.eventId()).orElseThrow());
        var alias = variant(event, newEventId(), event.paymentTransactionId(), invoice, event.reservationId(), 1000, "VND");
        var aliasAck = online.applyVerified(alias).ack();
        assertEquals(alias.eventId(), aliasAck.eventId());
        assertEquals(ack.applicationId(), aliasAck.applicationId());
        assertEquals(ack.appliedAt(), aliasAck.appliedAt());
        assertEquals(aliasAck, restarted.findAck(alias.eventId()).orElseThrow());
        assertEquals(1, onlineCount(invoice));
        var paid = invoices.findById(invoice, owner);
        assertEquals(InvoiceStatus.PAID, paid.status());
        assertEquals(1000, paid.paidAmount());
        assertEquals(0, paid.outstandingAmount());
        assertEquals(before.originalDueDate(), paid.originalDueDate());
        assertEquals(before.dueDate(), paid.dueDate());
        assertEquals(linesBefore, jdbc.queryForList("SELECT * FROM invoice_lines WHERE invoice_id=? ORDER BY id", invoice.toString()));
        var reservation = reservations.find(event.paymentTransactionId()).orElseThrow();
        assertEquals(APPLIED, reservation.status());
        assertEquals("ONLINE_LEDGER_APPLIED", reservation.resolutionReason());
        assertEquals("APPROVED", extensionStatus(approved.id()));
        assertEquals("CLOSED_PAID", extensionStatus(pending.id()));
        assertEquals(1, notificationCount(invoice, "PAYMENT_SUCCEEDED"));
        assertEquals(1, notificationCount(invoice, "INVOICE_EXTENSION_RESOLVED"));
    }

    @Test
    void rejectsBothReusePatternsAndPersistsConflictOnce() {
        var event = prepared(invoice, 1000);
        var ack = online.applyVerified(event).ack();
        var edited = variant(event, event.eventId(), event.paymentTransactionId(), invoice, event.reservationId(), 999, "VND");
        assertEquals("EVENT_ID_PAYLOAD_CONFLICT", online.applyVerified(edited).conflictReason());
        assertEquals("EVENT_ID_PAYLOAD_CONFLICT", online.applyVerified(edited).conflictReason());
        assertEquals(1, observations(event.eventId()));
        assertEquals(ack, online.findAck(event.eventId()).orElseThrow());
        var alias = variant(edited, newEventId(), edited.paymentTransactionId(), invoice, edited.reservationId(), 999, "VND");
        assertEquals("PAYMENT_TRANSACTION_PAYLOAD_CONFLICT", online.applyVerified(alias).conflictReason());
        assertEquals(1, observations(alias.eventId()));
        assertTrue(online.findAck(alias.eventId()).isEmpty());
        assertEquals(1, onlineCount(invoice));
    }

    @Test
    void invalidIdentityCurrencyAndAmountNeverApply() {
        var wrongInvoice = prepared(invoice, 1000);
        UUID otherInvoice = createIssuedInvoice();
        var wrongInvoiceEvent = new PaymentSucceeded(wrongInvoice.eventId(), wrongInvoice.eventType(), 1,
                wrongInvoice.paymentTransactionId(), otherInvoice, UUID.fromString(propertyId), wrongInvoice.reservationId(),
                1000, "VND", "PAYOS", 123, wrongInvoice.paymentLinkId(), null, wrongInvoice.verifiedAt());
        assertRejected(wrongInvoiceEvent, "RESERVATION_IDENTITY_MISMATCH");
        assertRejected(variant(wrongInvoice, newEventId(), newTransactionId(), invoice, wrongInvoice.reservationId(),
                1000, "VND"), "RESERVATION_IDENTITY_MISMATCH");
        assertRejected(variant(wrongInvoice, newEventId(), newTransactionId(), invoice, UUID.randomUUID(),
                1000, "USD"), "INVALID_PAYMENT_SUCCEEDED_EVIDENCE");
        assertEquals(0, onlineCount(invoice));
        assertEquals(0, onlineCount(otherInvoice));
        assertEquals(1000, invoices.findById(invoice, owner).outstandingAmount());
    }

    @Test
    void reservedAndWrongReservationCannotBeApplied() {
        var notStarted = event(invoice, 1000, false);
        assertRejected(notStarted, "RESERVATION_NOT_READY");
        assertEquals(RESERVED, reservations.find(notStarted.paymentTransactionId()).orElseThrow().status());
        UUID other = createIssuedInvoice();
        var started = prepared(other, 1000);
        assertRejected(variant(started, started.eventId(), started.paymentTransactionId(), other, UUID.randomUUID(), 1000, "VND"),
                "RESERVATION_IDENTITY_MISMATCH");
        assertEquals(0, onlineCount(other));
    }

    @Test
    void rejectsOverpaymentAndSettlesOnlyTheRemainingPartialBalance() {
        seedHistoricalManualPayment(invoice, 300, "CASH", "historical-partial");
        var remaining = prepared(invoice, 700);
        assertRejected(variant(remaining, remaining.eventId(), remaining.paymentTransactionId(), invoice,
                remaining.reservationId(), 701, "VND"), "OUTSTANDING_OR_RESERVATION_AMOUNT_MISMATCH");
        assertEquals(700, invoices.findById(invoice, owner).outstandingAmount());
        assertEquals(CHECKOUT_STARTED, reservations.find(remaining.paymentTransactionId()).orElseThrow().status());

        UUID other = createIssuedInvoice();
        manual.apply(other, approvedReceipt(other, 300, "approved-partial"), owner);
        var event = prepared(other, 700);
        assertEquals(700, online.applyVerified(event).ack().appliedAmount());
        assertEquals(0, invoices.findById(other, owner).outstandingAmount());
        assertEquals(1, onlineCount(other));
        assertEquals(1000, count("SELECT SUM(amount) FROM payment_applications WHERE invoice_id=?", other.toString()));
    }

    @Test
    void concurrentAliasesWriteOneApplication() throws Exception {
        var original = prepared(invoice, 1000);
        var alias = variant(original, newEventId(), original.paymentTransactionId(), invoice, original.reservationId(), 1000, "VND");
        var both = race(() -> online.applyVerified(original).ack(), () -> online.applyVerified(alias).ack());
        assertEquals(both.getFirst().applicationId(), both.getLast().applicationId());
        assertEquals(1, onlineCount(invoice));
    }

    @Test
    void concurrentConflictingEventIdOnDifferentInvoicesBindsOnce() throws Exception {
        UUID other = createIssuedInvoice();
        var a = prepared(invoice, 1000);
        var b = prepared(other, 1000);
        var sameEvent = variant(b, a.eventId(), b.paymentTransactionId(), other, b.reservationId(), 1000, "VND");
        var decisions = race(() -> online.applyVerified(a), () -> online.applyVerified(sameEvent));
        assertEquals(1, decisions.stream().filter(decision -> decision.ack() != null).count());
        assertEquals(1, decisions.stream().filter(d -> "EVENT_ID_PAYLOAD_CONFLICT".equals(d.conflictReason())).count());
        assertEquals(1, onlineCount(invoice) + onlineCount(other));
        assertEquals(1, observations(a.eventId()));
    }

    @Test
    void onlineAndManualShareInvoiceLockAndKeepManualEvidence() throws Exception {
        var report = approvedReceipt(invoice, 300, "approved-race");
        var event = prepared(invoice, 1000);
        var results = race(() -> online.applyVerified(event).ack().applicationId().toString(), () -> {
            var conflict = assertThrows(ResponseStatusException.class, () -> manual.apply(invoice, report, owner));
            return conflict.getReason();
        });
        assertEquals("MANUAL_PAYMENT_RECONCILIATION_REQUIRED", results.getLast());
        assertEquals(1, onlineCount(invoice));
        assertEquals(0, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=? AND source_type='MANUAL'", invoice.toString()));
        assertEquals(1, count("SELECT COUNT(*) FROM manual_payment_reconciliation WHERE idempotency_key=?",
                report.idempotencyKey().toString()));
        assertEquals(0, invoices.findById(invoice, owner).outstandingAmount());
        assertEquals(0, count("SELECT COUNT(*) FROM payment_applications WHERE partial_approval_id=?", report.approvalId().toString()));
    }

    @Autowired com.rental.billing.service.PartialPaymentApprovalService approvals;

    private ManualInvoicePaymentService.Request approvedReceipt(UUID invoiceId, long amount, String reference) {
        var approval = approvals.approve(invoiceId, UUID.randomUUID(),
                new com.rental.billing.service.PartialPaymentApprovalService.Request(amount, "Test agreement"), owner);
        return new ManualInvoicePaymentService.Request(amount, ManualInvoicePaymentService.Method.CASH,
                reference, UUID.randomUUID(), approval.id());
    }

    @Test
    void approvalAndOnlineSettlementHaveOneConsistentDeadlineOutcome() throws Exception {
        var tenantAuth = new UsernamePasswordAuthenticationToken(tenant.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_TENANT")));
        var original = invoices.findById(invoice, owner);
        var requested = original.dueDate().plusDays(1);
        var pending = extensions.request(invoice, "Awaiting funds", requested, tenantAuth);
        var event = prepared(invoice, 1000);
        var outcomes = race(() -> {
            assertNotNull(online.applyVerified(event).ack());
            return "PAID";
        }, () -> {
            try {
                return extensions.review(invoice, pending.id(), PaymentExtensionService.Decision.APPROVED, "Agreed", owner)
                        .status().name();
            } catch (ResponseStatusException ex) {
                assertEquals("EXTENSION_ALREADY_RESOLVED", ex.getReason());
                return "CLOSED_PAID";
            }
        });
        var details = extensions.details(invoice, tenantAuth);
        assertEquals(outcomes.getLast(), details.history().getFirst().status().name());
        boolean approved = "APPROVED".equals(outcomes.getLast());
        assertEquals(approved ? requested : original.dueDate(), details.effectiveDueDate());
        assertEquals(approved ? 1 : 0, details.approvedCount());
        assertEquals(original.originalDueDate(), details.originalDueDate());
        assertEquals(0, invoices.findById(invoice, owner).outstandingAmount());
    }

    @Test
    void lateDatabaseFailureRollsBackLedgerInvoiceReservationAndExtension() {
        var tenantAuth = new UsernamePasswordAuthenticationToken(tenant.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_TENANT")));
        var request = extensions.request(invoice, "test rollback", invoices.findById(invoice, owner).dueDate().plusDays(1), tenantAuth);
        var event = prepared(invoice, 1000);
        jdbc.execute("ALTER TABLE billing_online_payment_decisions ADD CONSTRAINT it_block_ack CHECK (application_id IS NULL)");
        try {
            var failure = assertThrows(DataAccessException.class, () -> online.applyVerified(event));
            assertTrue(failure.getMostSpecificCause().getMessage().contains("it_block_ack"));
            assertTrue(online.findAck(event.eventId()).isEmpty());
            assertEquals(0, onlineCount(invoice));
            assertEquals(1000, invoices.findById(invoice, owner).outstandingAmount());
            assertEquals(CHECKOUT_STARTED, reservations.find(event.paymentTransactionId()).orElseThrow().status());
            assertEquals("PENDING", extensionStatus(request.id()));
        } finally {
            jdbc.execute("ALTER TABLE billing_online_payment_decisions DROP CHECK it_block_ack");
        }
        assertNotNull(online.applyVerified(event).ack());
        assertEquals("CLOSED_PAID", extensionStatus(request.id()));
    }

    private UUID createIssuedInvoice() {
        var input = new InvoiceRequest(UUID.fromString(propertyId), UUID.fromString(roomId), UUID.randomUUID(),
                tenant, "2026-12", List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "IT rent", BigDecimal.ONE, 1000L)));
        UUID id = UUID.fromString(seedHistoricalDraft(input, owner).id());
        issueHistoricalFixture(id, owner);
        return id;
    }

    private PaymentSucceeded prepared(UUID invoiceId, long amount) {
        return event(invoiceId, amount, true);
    }

    private PaymentSucceeded event(UUID invoiceId, long amount, boolean prepare) {
        UUID tx = newTransactionId();
        var reservation = reservations.reserve(new InvoicePaymentReservationService.Request(invoiceId, tx, tenant, amount, "VND"));
        assertEquals(RESERVED, reservation.status());
        if (prepare) assertEquals(CHECKOUT_STARTED, reservations.prepareCheckout(tx, reservation.reservationId()).status());
        return new PaymentSucceeded(newEventId(), "PaymentSucceeded", 1, tx, invoiceId, UUID.fromString(propertyId),
                reservation.reservationId(), amount, "VND", "PAYOS", 1000,
                UUID.randomUUID().toString().replace("-", ""), "fixture-reference", Instant.now());
    }

    private PaymentSucceeded variant(PaymentSucceeded event, UUID id, UUID tx, UUID invoiceId,
                                     UUID reservationId, long amount, String currency) {
        return new PaymentSucceeded(id, event.eventType(), event.schemaVersion(), tx, invoiceId, event.propertyId(),
                reservationId, amount, currency, event.provider(), event.orderCode(), event.paymentLinkId(),
                event.providerReference(), event.verifiedAt());
    }

    private UUID newEventId() {
        UUID id = UUID.randomUUID();
        eventIds.add(id);
        return id;
    }

    private UUID newTransactionId() {
        UUID id = UUID.randomUUID();
        transactionIds.add(id);
        return id;
    }

    private ManualInvoicePaymentService.Request manualRequest(long amount) {
        return new ManualInvoicePaymentService.Request(amount, ManualInvoicePaymentService.Method.CASH,
                "fixture-" + UUID.randomUUID(), UUID.randomUUID());
    }

    private long onlineCount(UUID id) {
        return count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=? AND source_type='PAYMENT_SERVICE'", id.toString());
    }

    private long observations(UUID eventId) {
        return count("SELECT COUNT(*) FROM billing_online_payment_reconciliation WHERE event_id=?", eventId.toString());
    }

    private String extensionStatus(UUID id) {
        return jdbc.queryForObject("SELECT status FROM invoice_payment_extensions WHERE id=?", String.class, id.toString());
    }

    private void assertRejected(PaymentSucceeded event, String reason) {
        assertEquals(reason, online.applyVerified(event).conflictReason());
        assertTrue(online.findAck(event.eventId()).isEmpty());
        assertEquals(1, observations(event.eventId()));
    }

    private <T> List<T> race(Callable<T> left, Callable<T> right) throws Exception {
        var start = new CyclicBarrier(2);
        var a = workers.submit(() -> { start.await(10, TimeUnit.SECONDS); return left.call(); });
        var b = workers.submit(() -> { start.await(10, TimeUnit.SECONDS); return right.call(); });
        return List.of(a.get(25, TimeUnit.SECONDS), b.get(25, TimeUnit.SECONDS));
    }
}
