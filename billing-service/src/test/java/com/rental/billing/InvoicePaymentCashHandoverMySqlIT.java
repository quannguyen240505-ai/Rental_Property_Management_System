package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

import com.rental.billing.dto.InvoiceLineRequest;
import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.entity.InvoiceLineType;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.service.InvoicePaymentCashHandoverService;
import com.rental.billing.service.InvoicePaymentCollectionService;
import com.rental.billing.service.InvoicePaymentReservationService;
import com.rental.billing.service.ManualInvoicePaymentService;
import com.rental.billing.service.PartialPaymentApprovalService;
import com.rental.billing.service.PaymentExtensionService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;

class InvoicePaymentCashHandoverMySqlIT extends MySqlIntegrationTestSupport {
    @Autowired private InvoicePaymentCollectionService collections;
    @Autowired private InvoicePaymentCashHandoverService handovers;
    @Autowired private PartialPaymentApprovalService approvals;
    @Autowired private PaymentExtensionService extensions;
    @Autowired private InvoicePaymentReservationService reservations;

    private final UUID tenantId = UUID.randomUUID();
    private final UUID staffId = UUID.randomUUID();
    private UUID invoiceId;
    private UUID collectionId;

    @BeforeEach
    void createInvoiceFixture() {
        when(meterPropertyVerifier.assignedProperties()).thenReturn(List.of(propertyId));
        var request = new InvoiceRequest(UUID.fromString(propertyId), UUID.fromString(roomId), UUID.randomUUID(), tenantId,
                "2026-12", List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "Rent", BigDecimal.ONE, 1000L)));
        invoiceId = UUID.fromString(seedHistoricalDraft(request, owner).id());
        issueHistoricalFixture(invoiceId, owner);
    }

    @AfterEach
    void cleanupHandoverEvidence() {
        if (jdbc == null || invoiceId == null) return;
        jdbc.update("DELETE FROM invoice_payment_cash_handovers WHERE invoice_id=?", invoiceId.toString());
        jdbc.update("DELETE FROM invoice_payment_collections WHERE invoice_id=?", invoiceId.toString());
    }

    @Test
    void staffCanHandOverWholeCashReceiptEvenWhenCollectionNeedsReconciliation() {
        reserve(1000);
        var receipt = record(400, ManualInvoicePaymentService.Method.CASH, null, staffId, "cash-ref-1");
        assertEquals("ONLINE_RESERVATION_ACTIVE", receipt.discrepancyCode());

        var handover = handovers.request(invoiceId, receipt.id(), request("bag-1", UUID.randomUUID()), actor(staffId, "STAFF"));
        assertEquals("PENDING_OWNER_CONFIRMATION", handover.status());
        assertEquals(receipt.id(), handover.collectionId());
        assertEquals(400L, handover.amount());
        assertEquals("cash-ref-1", handover.collectionReference());
        assertEquals("bag-1", handover.reference());
        assertEquals(staffId, handover.staffUserId());
        assertNotNull(handover.handedOverAt());
        assertNull(handover.confirmedBy());
        assertNull(handover.confirmedAt());
        assertEquals(handover, handovers.get(invoiceId, receipt.id(), actor(staffId, "STAFF")));
    }

    @Test
    void staffCannotRequestOrReadAnotherStaffCollection() {
        var receipt = record(1000, ManualInvoicePaymentService.Method.CASH, null, staffId, "private-ref");
        var otherStaff = actor(UUID.randomUUID(), "STAFF");
        assertStatus(404, () -> handovers.request(invoiceId, receipt.id(), request("bag", UUID.randomUUID()), otherStaff));
        assertStatus(404, () -> handovers.get(invoiceId, receipt.id(), otherStaff));
        assertEquals(0, handoverCount());
    }

    @Test
    void staffOutsidePropertyAssignmentCannotRequestHandover() {
        var receipt = record(1000, ManualInvoicePaymentService.Method.CASH, null, staffId, "scope-ref");
        var retry = request("authorized-bag", UUID.randomUUID());
        var created = handovers.request(invoiceId, receipt.id(), retry, actor(staffId, "STAFF"));
        assertEquals(1, handoverCount());

        when(meterPropertyVerifier.assignedProperties()).thenReturn(List.of());
        assertStatus(403, () -> handovers.request(invoiceId, receipt.id(), retry, actor(staffId, "STAFF")));
        assertStatus(403, () -> handovers.get(invoiceId, receipt.id(), actor(staffId, "STAFF")));
        assertEquals(1, handoverCount());
        assertEquals(created.id().toString(), jdbc.queryForObject(
                "SELECT id FROM invoice_payment_cash_handovers WHERE collection_id=?", String.class,
                receipt.id().toString()));
    }

    @Test
    void ownerConfirmsHandoverAndCollectorCannotSelfConfirm() {
        var receipt = record(1000, ManualInvoicePaymentService.Method.CASH, null, staffId, "owner-confirm-ref");
        var pending = handovers.request(invoiceId, receipt.id(), request("bag-2", UUID.randomUUID()), actor(staffId, "STAFF"));
        assertStatus(403, () -> handovers.confirm(invoiceId, receipt.id(), confirmation(UUID.randomUUID()), actor(staffId, "OWNER")));

        var confirmed = handovers.confirm(invoiceId, receipt.id(), confirmation(UUID.randomUUID()), owner);
        assertEquals("CONFIRMED", confirmed.status());
        assertNotNull(confirmed.confirmedBy());
        assertNotEquals(staffId, confirmed.confirmedBy());
        assertNotNull(confirmed.confirmedAt());
        assertEquals(pending.id(), confirmed.id());
        assertEquals(confirmed, handovers.get(invoiceId, receipt.id(), owner));
    }

    @Test
    void tenantAndCustomerCannotUseHandoverOperations() {
        var receipt = record(1000, ManualInvoicePaymentService.Method.CASH, null, staffId, "role-ref");
        for (String role : List.of("TENANT", "CUSTOMER")) {
            Authentication user = actor(UUID.randomUUID(), role);
            assertStatus(403, () -> handovers.request(invoiceId, receipt.id(), request("bag", UUID.randomUUID()), user));
            assertStatus(403, () -> handovers.get(invoiceId, receipt.id(), user));
            assertStatus(403, () -> handovers.confirm(invoiceId, receipt.id(), confirmation(UUID.randomUUID()), user));
        }
        assertEquals(0, handoverCount());
    }

    @Test
    void bankTransferCollectionCannotBeHandedOverAsCash() {
        var receipt = record(1000, ManualInvoicePaymentService.Method.BANK_TRANSFER, null, staffId, "bank-ref");
        assertStatus(409, () -> handovers.request(invoiceId, receipt.id(), request("bag", UUID.randomUUID()),
                actor(staffId, "STAFF")));
        assertEquals(0, handoverCount());
    }

    @Test
    void requestAndConfirmationRetriesAreIdempotentAndChangedRetriesConflict() {
        var receipt = record(1000, ManualInvoicePaymentService.Method.CASH, null, staffId, "retry-ref");
        UUID requestKey = UUID.randomUUID();
        var initial = handovers.request(invoiceId, receipt.id(), request("cashbox-17", requestKey), actor(staffId, "STAFF"));
        assertEquals(initial, handovers.request(invoiceId, receipt.id(), request(" cashbox-17 ", requestKey), actor(staffId, "STAFF")));
        assertStatus(409, () -> handovers.request(invoiceId, receipt.id(), request("cashbox-18", requestKey), actor(staffId, "STAFF")));

        UUID confirmationKey = UUID.randomUUID();
        var confirmed = handovers.confirm(invoiceId, receipt.id(), confirmation(confirmationKey), owner);
        assertEquals(confirmed, handovers.confirm(invoiceId, receipt.id(), confirmation(confirmationKey), owner));
        assertStatus(409, () -> handovers.confirm(invoiceId, receipt.id(), confirmation(UUID.randomUUID()), owner));
        assertEquals(1, handoverCount());
    }

    @Test
    void collectionCanHaveOnlyOneHandoverRequest() {
        var receipt = record(1000, ManualInvoicePaymentService.Method.CASH, null, staffId, "once-ref");
        handovers.request(invoiceId, receipt.id(), request("bag-a", UUID.randomUUID()), actor(staffId, "STAFF"));
        assertStatus(409, () -> handovers.request(invoiceId, receipt.id(), request("bag-b", UUID.randomUUID()),
                actor(staffId, "STAFF")));
        assertEquals(1, handoverCount());
    }

    @Test
    void concurrentRequestForSameCollectionCreatesOneHandover() throws Exception {
        var receipt = record(1000, ManualInvoicePaymentService.Method.CASH, null, staffId, "concurrent-ref");
        var retry = request("cashbox-race", UUID.randomUUID());
        var results = race(
                () -> handovers.request(invoiceId, receipt.id(), retry, actor(staffId, "STAFF")),
                () -> handovers.request(invoiceId, receipt.id(), retry, actor(staffId, "STAFF")));
        assertEquals(results.getFirst(), results.getLast());
        assertEquals(1, handoverCount());
    }

    @Test
    void concurrentOwnerConfirmationsAreIdempotentAndSingle() throws Exception {
        var receipt = record(1000, ManualInvoicePaymentService.Method.CASH, null, staffId, "confirm-race-ref");
        handovers.request(invoiceId, receipt.id(), request("confirm-race-bag", UUID.randomUUID()), actor(staffId, "STAFF"));
        var retry = confirmation(UUID.randomUUID());
        var results = race(() -> handovers.confirm(invoiceId, receipt.id(), retry, owner),
                () -> handovers.confirm(invoiceId, receipt.id(), retry, owner));
        assertEquals(results.getFirst(), results.getLast());
        assertEquals("CONFIRMED", results.getFirst().status());
        assertEquals(1, handoverCount());
    }

    @Test
    void handoverLeavesLedgerDebtApprovalExtensionAndOnlineReservationUntouched() {
        UUID approvalId = approvals.approve(invoiceId, UUID.randomUUID(),
                new PartialPaymentApprovalService.Request(300L, "Approved cash installment"), owner).id();
        var tenant = actor(tenantId, "TENANT");
        var invoice = invoices.findById(invoiceId, owner);
        var extension = extensions.request(invoiceId, "Need more time", invoice.dueDate().plusDays(2), tenant);
        var reservation = reserve(1000);
        var receipt = record(300, ManualInvoicePaymentService.Method.CASH, approvalId, staffId, "partial-cash-ref");
        assertEquals("ONLINE_RESERVATION_ACTIVE", receipt.discrepancyCode());

        long paidBefore = invoices.findById(invoiceId, owner).paidAmount();
        long ledgerBefore = count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?", invoiceId.toString());
        var approvalBefore = approvals.list(invoiceId, owner).getFirst().status();
        var extensionBefore = extensions.history(invoiceId, tenant).getFirst().status();
        var reservationBefore = reservations.find(reservation.request().paymentTransactionId()).orElseThrow().status();
        var invoiceStatusBefore = invoices.findById(invoiceId, owner).status();

        var pending = handovers.request(invoiceId, receipt.id(), request("partial-cashbox", UUID.randomUUID()), actor(staffId, "STAFF"));
        handovers.confirm(invoiceId, receipt.id(), confirmation(UUID.randomUUID()), owner);

        assertEquals("CONFIRMED", handovers.get(invoiceId, receipt.id(), owner).status());
        assertEquals(paidBefore, invoices.findById(invoiceId, owner).paidAmount());
        assertEquals(1000L, invoices.findById(invoiceId, owner).outstandingAmount());
        assertEquals(invoiceStatusBefore, invoices.findById(invoiceId, owner).status());
        assertEquals(ledgerBefore, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?", invoiceId.toString()));
        assertEquals(approvalBefore, approvals.list(invoiceId, owner).getFirst().status());
        assertEquals(PartialPaymentApprovalService.Status.AVAILABLE, approvals.list(invoiceId, owner).getFirst().status());
        assertEquals(extensionBefore, extensions.history(invoiceId, tenant).getFirst().status());
        assertEquals(PaymentExtensionService.Status.PENDING, extensions.history(invoiceId, tenant).getFirst().status());
        assertEquals(reservationBefore, reservations.find(reservation.request().paymentTransactionId()).orElseThrow().status());
        assertEquals(InvoicePaymentReservationService.Status.RESERVED, reservationBefore);
        assertEquals(0, notificationCount(invoiceId, "PAYMENT_SUCCEEDED"));
        assertEquals(300L, pending.amount());
        assertEquals(1, handoverCount());
    }

    @Test
    void requestAndConfirmationDatabaseFailuresRollbackTheirOwnTransactions() {
        var receipt = record(1000, ManualInvoicePaymentService.Method.CASH, null, staffId, "rollback-ref");
        jdbc.execute("""
                CREATE TRIGGER it_reject_cash_handover_insert BEFORE INSERT ON invoice_payment_cash_handovers
                FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'test-only cash handover insert failure'
                """);
        try {
            assertThrows(DataAccessException.class,
                    () -> handovers.request(invoiceId, receipt.id(), request("rollback-bag", UUID.randomUUID()), actor(staffId, "STAFF")));
            assertEquals(0, handoverCount());
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS it_reject_cash_handover_insert");
        }

        handovers.request(invoiceId, receipt.id(), request("rollback-bag", UUID.randomUUID()), actor(staffId, "STAFF"));
        jdbc.execute("""
                CREATE TRIGGER it_reject_cash_handover_confirm BEFORE UPDATE ON invoice_payment_cash_handovers
                FOR EACH ROW
                BEGIN
                    IF NEW.status = 'CONFIRMED' THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'test-only cash handover confirm failure';
                    END IF;
                END
                """);
        try {
            assertThrows(DataAccessException.class,
                    () -> handovers.confirm(invoiceId, receipt.id(), confirmation(UUID.randomUUID()), owner));
            assertEquals("PENDING_OWNER_CONFIRMATION", handovers.get(invoiceId, receipt.id(), owner).status());
            assertNull(handovers.get(invoiceId, receipt.id(), owner).confirmedBy());
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS it_reject_cash_handover_confirm");
        }
    }

    private InvoicePaymentCollectionService.Collection record(long amount, ManualInvoicePaymentService.Method method,
            UUID approvalId, UUID staff, String reference) {
        var result = collections.record(invoiceId, new ManualInvoicePaymentService.Request(
                amount, method, reference, UUID.randomUUID(), approvalId), actor(staff, "STAFF"));
        collectionId = result.id();
        return result;
    }

    private InvoicePaymentReservationService.Reservation reserve(long amount) {
        return reservations.reserve(new InvoicePaymentReservationService.Request(
                invoiceId, UUID.randomUUID(), tenantId, amount, "VND"));
    }

    private static InvoicePaymentCashHandoverService.Request request(String reference, UUID key) {
        return new InvoicePaymentCashHandoverService.Request(reference, key);
    }

    private static InvoicePaymentCashHandoverService.ConfirmationRequest confirmation(UUID key) {
        return new InvoicePaymentCashHandoverService.ConfirmationRequest(key);
    }

    private long handoverCount() {
        return count("SELECT COUNT(*) FROM invoice_payment_cash_handovers WHERE invoice_id=?", invoiceId.toString());
    }

    private <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<T> a = workers.submit(() -> { ready.countDown(); awaitSignal(start); return first.call(); });
        Future<T> b = workers.submit(() -> { ready.countDown(); awaitSignal(start); return second.call(); });
        awaitSignal(ready);
        start.countDown();
        try {
            return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        } catch (ExecutionException failure) {
            throw new AssertionError("Concurrent handover request failed", failure.getCause());
        } finally {
            start.countDown();
        }
    }

    private static Authentication actor(UUID id, String role) {
        return new UsernamePasswordAuthenticationToken(id.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private static void assertStatus(int status, Executable action) {
        assertEquals(status, assertThrows(ResponseStatusException.class, action).getStatusCode().value());
    }
}
