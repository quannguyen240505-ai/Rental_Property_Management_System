package com.rental.billing;

import com.rental.billing.dto.InvoiceLineRequest;
import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.entity.InvoiceLineType;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.service.InvoicePaymentCollectionService;
import com.rental.billing.service.ManualInvoicePaymentService;
import com.rental.billing.service.PartialPaymentApprovalService;
import com.rental.billing.service.PaymentExtensionService;
import com.rental.billing.service.OnlineInvoicePaymentService;
import com.rental.billing.service.InvoicePaymentReservationService;
import com.rental.billing.service.OnlineInvoicePaymentService.PaymentSucceeded;
import com.rental.billing.repository.InvoiceRepository;
import java.time.Instant;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InvoicePaymentCollectionMySqlIT extends MySqlIntegrationTestSupport {
    @Autowired private InvoicePaymentCollectionService collections;
    @Autowired private ManualInvoicePaymentService manual;
    @Autowired private PartialPaymentApprovalService approvals;
    @Autowired private PaymentExtensionService extensions;
    @Autowired private OnlineInvoicePaymentService online;
    @Autowired private InvoicePaymentReservationService reservations;
    @MockitoSpyBean private InvoiceRepository invoiceRepository;
    @PersistenceContext private EntityManager entityManager;

    private final UUID staffId = UUID.randomUUID();
    private final UUID tenantId = UUID.randomUUID();
    private final Set<UUID> onlineEventIds = new HashSet<>();
    private final Set<UUID> onlineTransactionIds = new HashSet<>();
    private UUID invoiceId;

    @BeforeEach
    void seedInvoice() {
        invoiceId = createInvoice();
        when(meterPropertyVerifier.assignedProperties()).thenReturn(List.of(propertyId));
    }

    @AfterEach
    void removeCollections() {
        for (UUID tx : onlineTransactionIds) {
            jdbc.update("UPDATE billing_online_payment_decisions SET application_id=NULL WHERE payment_transaction_id=?", tx.toString());
            jdbc.update("DELETE FROM billing_online_payment_decisions WHERE payment_transaction_id=?", tx.toString());
        }
        for (UUID event : onlineEventIds) {
            jdbc.update("DELETE FROM billing_online_payment_reconciliation WHERE event_id=?", event.toString());
            jdbc.update("DELETE FROM billing_online_payment_events WHERE event_id=?", event.toString());
        }
        jdbc.update("DELETE FROM invoice_payment_collections WHERE property_id = ?", propertyId);
    }

    @Test
    void recordsServerIdentityWithoutChangingInvoiceLedgerOrExtension() {
        var dueDate = invoices.findById(invoiceId, owner).dueDate();
        var extension = extensions.request(invoiceId, "Need more time", dueDate.plusDays(1),
                actor(tenantId, "TENANT"));
        var collection = collections.record(invoiceId, request(100, UUID.randomUUID(), null), staff());
        assertEquals(invoiceId, collection.invoiceId());
        assertEquals(staffId, collection.staffUserId());
        assertEquals(UUID.fromString(propertyId), collection.propertyId());
        assertEquals("PENDING_OWNER_VERIFICATION", collection.status());
        assertEquals("receipt", collection.reference());
        assertEquals(100L, collection.amount());
        assertNotNull(collection.recordedAt());
        assertNull(collection.discrepancyCode());
        assertEquals(1, count("SELECT COUNT(*) FROM invoice_payment_collections WHERE staff_user_id = ?",
                staffId.toString()));
        assertInvoiceUnchanged();
        assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM invoice_payment_extensions WHERE id = ?",
                String.class, extension.id().toString()));
    }

    @Test
    void failsClosedForForeignOrMissingAssignmentAndOtherRoles() {
        var request = request(100, UUID.randomUUID(), null);
        when(meterPropertyVerifier.assignedProperties()).thenReturn(List.of(UUID.randomUUID().toString()));
        assertStatus(403, () -> collections.record(invoiceId, request, staff()));
        when(meterPropertyVerifier.assignedProperties()).thenReturn(List.of());
        assertStatus(403, () -> collections.record(invoiceId, request, staff()));
        when(meterPropertyVerifier.assignedProperties()).thenThrow(
                new ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE));
        assertStatus(503, () -> collections.record(invoiceId, request, staff()));
        for (String role : List.of("OWNER", "TENANT", "CUSTOMER")) {
            assertStatus(403, () -> collections.record(invoiceId, request, actor(UUID.randomUUID(), role)));
        }
        assertEquals(0, collectionCount(invoiceId));
    }

    @Test
    void recordsApprovedPartialWithoutCreatingOrConsumingApproval() {
        UUID approvalId = UUID.randomUUID();
        approvals.approve(invoiceId, approvalId, new PartialPaymentApprovalService.Request(30L, "Approved"), owner);
        var first = collections.record(invoiceId, request(30, UUID.randomUUID(), approvalId), staff());
        var second = collections.record(invoiceId, new ManualInvoicePaymentService.Request(30L,
                ManualInvoicePaymentService.Method.BANK_TRANSFER, "second", UUID.randomUUID(), approvalId), staff());
        assertNull(first.discrepancyCode());
        assertNull(second.discrepancyCode());
        assertEquals(approvalId, first.approvalId());
        assertEquals(approvalId, second.approvalId());
        assertEquals(2, collectionCount(invoiceId));
        var approval = approvals.list(invoiceId, owner).getFirst();
        assertEquals(1, approvals.list(invoiceId, owner).size());
        assertEquals(PartialPaymentApprovalService.Status.AVAILABLE, approval.status());
        assertNull(approval.applicationId());
        assertInvoiceUnchanged();
    }

    @Test
    void rejectsInvalidInputButPersistsMissingOrUnknownApproval() {
        assertStatus(400, () -> collections.record(invoiceId, request(0, UUID.randomUUID(), null), staff()));
        assertStatus(400, () -> collections.record(invoiceId, new ManualInvoicePaymentService.Request(100L,
                null, "receipt", UUID.randomUUID(), null), staff()));
        assertEquals(0, collectionCount(invoiceId));
        var missing = collections.record(invoiceId, request(20, UUID.randomUUID(), null), staff());
        UUID unknown = UUID.randomUUID();
        var unmatched = collections.record(invoiceId, new ManualInvoicePaymentService.Request(20L,
                ManualInvoicePaymentService.Method.CASH, "unknown", UUID.randomUUID(), unknown), staff());
        assertEquals("PARTIAL_PAYMENT_APPROVAL_REQUIRED", missing.discrepancyCode());
        assertEquals("PARTIAL_PAYMENT_APPROVAL_NOT_MATCHED", unmatched.discrepancyCode());
        assertEquals(unknown, unmatched.approvalId());
        assertEquals(2, collectionCount(invoiceId));
        assertTrue(approvals.list(invoiceId, owner).isEmpty());
        assertInvoiceUnchanged();
    }

    @Test
    void pendingCollectionDoesNotReleaseOnlineReservation() {
        UUID reservation = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO invoice_payment_reservations
                    (id, invoice_id, payment_transaction_id, tenant_user_id, requested_amount, currency, status)
                VALUES (?, ?, ?, ?, 100, 'VND', 'RESERVED')
                """, reservation.toString(), invoiceId.toString(), UUID.randomUUID().toString(), tenantId.toString());
        var collection = collections.record(invoiceId, request(100, UUID.randomUUID(), null), staff());
        assertEquals("ONLINE_RESERVATION_ACTIVE", collection.discrepancyCode());
        assertEquals("RESERVED", jdbc.queryForObject("SELECT status FROM invoice_payment_reservations WHERE id = ?",
                String.class, reservation.toString()));
        assertEquals(1, collectionCount(invoiceId));
        assertInvoiceUnchanged();
    }

    @Test
    void replaysExactlyAndRejectsChangedAmountAndInvoice() {
        UUID key = UUID.randomUUID();
        var request = request(100, key, null);
        var first = collections.record(invoiceId, request, staff());
        assertEquals(first, collections.record(invoiceId, request, staff()));
        assertStatus(409, () -> collections.record(invoiceId, request(90, key, null), staff()));
        UUID anotherInvoice = createInvoice();
        assertStatus(409, () -> collections.record(anotherInvoice, request, staff()));
        assertEquals(1, collectionCount(invoiceId));
        assertEquals(0, collectionCount(anotherInvoice));
    }

    @Test
    void concurrentDuplicateCreatesOneCollection() throws Exception {
        var request = request(100, UUID.randomUUID(), null);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        java.util.concurrent.Callable<InvoicePaymentCollectionService.Collection> collect = () -> {
            ready.countDown();
            awaitSignal(start);
            return collections.record(invoiceId, request, staff());
        };
        var first = workers.submit(collect);
        var second = workers.submit(collect);
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        start.countDown();
        assertEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        assertEquals(1, collectionCount(invoiceId));
        assertInvoiceUnchanged();
    }

    @Test
    void hidesAnotherStaffCollectionOnSameProperty() {
        UUID key = UUID.randomUUID();
        var request = request(100, key, null);
        var own = collections.record(invoiceId, request, staff());
        UUID otherStaff = UUID.randomUUID();
        var conflict = assertThrows(ResponseStatusException.class,
                () -> collections.record(invoiceId, request, actor(otherStaff, "STAFF")));
        assertEquals(409, conflict.getStatusCode().value());
        assertFalse(conflict.getBody().getDetail().contains(own.id().toString()));
        assertFalse(conflict.getBody().getDetail().contains("100"));
        assertFalse(conflict.getBody().getDetail().contains("receipt"));
        assertEquals(1, collectionCount(invoiceId));
        assertEquals(own.id().toString(), jdbc.queryForObject("SELECT id FROM invoice_payment_collections WHERE idempotency_key=?",
                String.class, key.toString()));
    }

    @Test
    void staffOutsideInvoicePropertyCannotProbeAnotherStaffKey() {
        UUID key = UUID.randomUUID();
        var request = request(100, key, null);
        var own = collections.record(invoiceId, request, staff());
        UUID otherProperty = UUID.randomUUID();
        when(meterPropertyVerifier.assignedProperties()).thenReturn(List.of(otherProperty.toString()));

        var conflict = assertThrows(ResponseStatusException.class,
                () -> collections.record(invoiceId, request, actor(UUID.randomUUID(), "STAFF")));

        assertEquals(403, conflict.getStatusCode().value());
        assertNoSensitiveCollectionDetails(conflict, own);
        assertEquals(1, collectionCount(invoiceId));
    }

    @Test
    void revokedAssignmentCannotReplayPreviouslyAuthorizedCollection() {
        UUID key = UUID.randomUUID();
        var request = request(100, key, null);
        var own = collections.record(invoiceId, request, staff());
        when(meterPropertyVerifier.assignedProperties()).thenReturn(List.of());

        var conflict = assertThrows(ResponseStatusException.class,
                () -> collections.record(invoiceId, request, staff()));

        assertEquals(403, conflict.getStatusCode().value());
        assertNoSensitiveCollectionDetails(conflict, own);
        assertEquals(1, collectionCount(invoiceId));
    }

    @Test
    void concurrentDifferentStaffUsingSameKeyCreatesOnePrivateCollection() throws Exception {
        UUID key = UUID.randomUUID();
        var request = request(100, key, null);
        UUID otherStaffId = UUID.randomUUID();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var first = workers.submit(() -> collectAfter(start, ready, request, staffId));
        var second = workers.submit(() -> collectAfter(start, ready, request, otherStaffId));
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        start.countDown();

        var firstResult = first.get(10, TimeUnit.SECONDS);
        var secondResult = second.get(10, TimeUnit.SECONDS);
        assertEquals(1, collectionCount(invoiceId));
        var persisted = jdbc.query("SELECT * FROM invoice_payment_collections WHERE idempotency_key=?",
                (row, index) -> new UUID[]{UUID.fromString(row.getString("id")),
                        UUID.fromString(row.getString("staff_user_id"))}, key.toString()).getFirst();
        assertTrue(persisted[1].equals(staffId) || persisted[1].equals(otherStaffId));
        var winnerResult = persisted[1].equals(staffId) ? firstResult : secondResult;
        var loserResult = persisted[1].equals(staffId) ? secondResult : firstResult;
        assertEquals(persisted[0], winnerResult.collection().id());
        assertEquals(409, loserResult.status());
        assertNoCollectionDetails(loserResult.conflict(), winnerResult.collection());
        assertInvoiceUnchanged();
    }

    private Collected collectAfter(CountDownLatch start, CountDownLatch ready,
            ManualInvoicePaymentService.Request request, UUID staff) throws Exception {
        ready.countDown();
        awaitSignal(start);
        try {
            return new Collected(collections.record(invoiceId, request, actor(staff, "STAFF")), null, 200);
        } catch (ResponseStatusException conflict) {
            return new Collected(null, conflict, conflict.getStatusCode().value());
        }
    }

    private static void assertNoCollectionDetails(ResponseStatusException conflict,
            InvoicePaymentCollectionService.Collection collection) {
        String detail = conflict.getBody().getDetail();
        assertEquals("IDEMPOTENCY_KEY_REUSED", detail);
        assertNoSensitiveCollectionDetails(conflict, collection);
    }

    private static void assertNoSensitiveCollectionDetails(ResponseStatusException conflict,
            InvoicePaymentCollectionService.Collection collection) {
        String detail = conflict.getBody().getDetail();
        assertFalse(detail.contains(collection.id().toString()));
        assertFalse(detail.contains(collection.invoiceId().toString()));
        assertFalse(detail.contains(collection.staffUserId().toString()));
        assertFalse(detail.contains(collection.reference()));
        assertFalse(detail.contains(String.valueOf(collection.amount())));
        assertFalse(detail.contains(String.valueOf(collection.approvalId())));
    }

    private record Collected(InvoicePaymentCollectionService.Collection collection,
            ResponseStatusException conflict, int status) {}

    @Test
    void concurrentManualSettlementPreservesStaffReceipt() throws Exception {
        var applied = new CountDownLatch(1);
        var scoped = new CountDownLatch(1);
        when(meterPropertyVerifier.assignedProperties()).thenAnswer(call -> {
            scoped.countDown();
            return List.of(propertyId);
        });
        var settlement = workers.submit(() -> newTransaction().executeWithoutResult(tx -> {
            manual.apply(invoiceId, new ManualInvoicePaymentService.Request(100L,
                    ManualInvoicePaymentService.Method.CASH, "owner receipt", UUID.randomUUID()), owner);
            applied.countDown();
            awaitSignal(scoped);
        }));
        awaitSignal(applied);
        var recording = workers.submit(() -> collections.record(invoiceId, request(100, UUID.randomUUID(), null), staff()));
        settlement.get(10, TimeUnit.SECONDS);
        var collection = recording.get(10, TimeUnit.SECONDS);
        assertEquals("PAYMENT_EXCEEDS_OUTSTANDING_AMOUNT", collection.discrepancyCode());
        assertEquals(100L, collection.amount());
        assertEquals(InvoiceStatus.PAID, invoices.findById(invoiceId, owner).status());
        assertEquals(1, collectionCount(invoiceId));
        assertEquals(1, ledgerCount());
    }

    @Test
    void collectionLocksFirstThenOnlineLedgerAppliesOnce() throws Exception {
        UUID approvalId = approvePartial(30);
        var event = preparedOnlinePayment();
        var intakeWritten = new CountDownLatch(1);
        var releaseIntake = new CountDownLatch(1);
        var collectionWorker = workers.submit(() -> newTransaction().executeWithoutResult(tx -> {
            var recorded = collections.record(invoiceId, request(30, UUID.randomUUID(), approvalId), staff());
            assertEquals("ONLINE_RESERVATION_ACTIVE", recorded.discrepancyCode());
            intakeWritten.countDown();
            awaitSignal(releaseIntake);
        }));
        var onlineWorker = new java.util.concurrent.FutureTask<OnlineInvoicePaymentService.Decision>(
                () -> online.applyVerified(event));
        try {
            if (!intakeWritten.await(10, TimeUnit.SECONDS)) {
                collectionWorker.get(1, TimeUnit.SECONDS);
                fail("Collection worker completed without persisting collection evidence");
            }
            workers.execute(onlineWorker);
        } finally {
            releaseIntake.countDown();
        }
        collectionWorker.get(10, TimeUnit.SECONDS);
        var decision = onlineWorker.get(10, TimeUnit.SECONDS);

        assertNotNull(decision.ack());
        assertEquals(1, count("SELECT COUNT(*) FROM invoice_payment_collections WHERE invoice_id=?", invoiceId.toString()));
        assertEquals(30L, recordedAmount());
        assertEquals(100L, invoices.findById(invoiceId, owner).paidAmount());
        assertEquals(0L, invoices.findById(invoiceId, owner).outstandingAmount());
        assertEquals(1, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=? AND source_type='PAYMENT_SERVICE'", invoiceId.toString()));
        assertEquals(0, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=? AND source_type='MANUAL'", invoiceId.toString()));
        assertEquals("APPLIED", reservationStatus(event.paymentTransactionId()));
        assertTrue(online.findAck(event.eventId()).isPresent());
        assertEquals(PartialPaymentApprovalService.Status.AVAILABLE, approvals.list(invoiceId, owner).getFirst().status());
    }

    @Test
    void onlineLedgerLocksFirstThenCollectionPreservesReceiptWithUpdatedDiscrepancy() throws Exception {
        UUID approvalId = approvePartial(30);
        var event = preparedOnlinePayment();
        var onlineLocked = new CountDownLatch(1);
        var releaseOnline = new CountDownLatch(1);
        var collectionAuthorized = new CountDownLatch(1);
        doAnswer(invocation -> {
            if (invoiceId.toString().equals(invocation.getArgument(0))) {
                var result = entityManager.createQuery("select i from Invoice i where i.id = :id", com.rental.billing.entity.Invoice.class)
                        .setParameter("id", invoiceId.toString())
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                        .getResultStream().findFirst();
                onlineLocked.countDown();
                awaitSignal(releaseOnline);
                return result;
            }
            return Optional.empty();
        }).when(invoiceRepository).findByIdForUpdate(invoiceId.toString());

        var onlineWorker = workers.submit(() -> online.applyVerified(event));
        java.util.concurrent.Future<InvoicePaymentCollectionService.Collection> collectionWorker = null;
        try {
            if (!onlineLocked.await(10, TimeUnit.SECONDS)) {
                onlineWorker.get(1, TimeUnit.SECONDS);
                fail("Online apply completed without acquiring the invoice lock");
            }
            doAnswer(invocation -> {
                collectionAuthorized.countDown();
                return List.of(propertyId);
            }).when(meterPropertyVerifier).assignedProperties();
            collectionWorker = workers.submit(() -> collections.record(
                    invoiceId, request(30, UUID.randomUUID(), approvalId), staff()));
            assertTrue(collectionAuthorized.await(10, TimeUnit.SECONDS),
                    "Collection worker did not pass assignment authorization while online held the invoice lock");
            assertFalse(collectionWorker.isDone(),
                    "Collection should be waiting for the invoice lock held by online apply");
        } finally {
            releaseOnline.countDown();
        }
        var decision = onlineWorker.get(10, TimeUnit.SECONDS);
        assertNotNull(decision.ack());
        assertNotNull(collectionWorker);
        var collection = collectionWorker.get(10, TimeUnit.SECONDS);

        assertEquals("PAYMENT_EXCEEDS_OUTSTANDING_AMOUNT", collection.discrepancyCode());
        assertEquals(30L, collection.amount());
        assertEquals(1, count("SELECT COUNT(*) FROM invoice_payment_collections WHERE invoice_id=?", invoiceId.toString()));
        assertEquals(100L, invoices.findById(invoiceId, owner).paidAmount());
        assertEquals(0L, invoices.findById(invoiceId, owner).outstandingAmount());
        assertEquals(1, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=? AND source_type='PAYMENT_SERVICE'", invoiceId.toString()));
        assertEquals(0, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=? AND source_type='MANUAL'", invoiceId.toString()));
        assertEquals("APPLIED", reservationStatus(event.paymentTransactionId()));
        assertTrue(online.findAck(event.eventId()).isPresent());
        assertEquals(PartialPaymentApprovalService.Status.AVAILABLE, approvals.list(invoiceId, owner).getFirst().status());
    }

    private UUID approvePartial(long amount) {
        return approvals.approve(invoiceId, UUID.randomUUID(),
                new PartialPaymentApprovalService.Request(amount, "Approved before collection"), owner).id();
    }

    private PaymentSucceeded preparedOnlinePayment() {
        UUID transactionId = UUID.randomUUID();
        onlineTransactionIds.add(transactionId);
        var reservation = reservations.reserve(new InvoicePaymentReservationService.Request(
                invoiceId, transactionId, tenantId, 100, "VND"));
        assertEquals(InvoicePaymentReservationService.Status.RESERVED, reservation.status());
        assertEquals(InvoicePaymentReservationService.Status.CHECKOUT_STARTED,
                reservations.prepareCheckout(transactionId, reservation.reservationId()).status());
        UUID eventId = UUID.randomUUID();
        onlineEventIds.add(eventId);
        return new PaymentSucceeded(eventId, "PaymentSucceeded", 1, transactionId, invoiceId,
                UUID.fromString(propertyId), reservation.reservationId(), 100, "VND", "PAYOS", 1000,
                UUID.randomUUID().toString().replace("-", ""), "fixture-reference", Instant.now());
    }

    private long recordedAmount() {
        return count("SELECT amount FROM invoice_payment_collections WHERE invoice_id=?", invoiceId.toString());
    }

    private String reservationStatus(UUID transactionId) {
        return jdbc.queryForObject("SELECT status FROM invoice_payment_reservations WHERE payment_transaction_id=?",
                String.class, transactionId.toString());
    }

    @Test
    void rollsBackCollectionWithTransaction() {
        var request = request(100, UUID.randomUUID(), null);
        newTransaction().executeWithoutResult(tx -> {
            collections.record(invoiceId, request, staff());
            assertEquals(1, collectionCount(invoiceId));
            tx.setRollbackOnly();
        });
        assertEquals(0, collectionCount(invoiceId));
        collections.record(invoiceId, request, staff());
        assertEquals(1, collectionCount(invoiceId));
        assertInvoiceUnchanged();
    }

    private UUID createInvoice() {
        var request = new InvoiceRequest(UUID.fromString(propertyId), UUID.fromString(roomId), UUID.randomUUID(),
                tenantId, "2026-12", List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "Rent", BigDecimal.ONE, 100L)));
        UUID id = UUID.fromString(seedHistoricalDraft(request, owner).id());
        issueHistoricalFixture(id, owner);
        return id;
    }

    private void assertInvoiceUnchanged() {
        var invoice = invoices.findById(invoiceId, owner);
        assertEquals(InvoiceStatus.ISSUED, invoice.status());
        assertEquals(0L, invoice.paidAmount());
        assertEquals(0, ledgerCount());
    }

    private long ledgerCount() {
        return count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id = ?", invoiceId.toString());
    }

    private long collectionCount(UUID invoice) {
        return count("SELECT COUNT(*) FROM invoice_payment_collections WHERE invoice_id = ?", invoice.toString());
    }

    private UsernamePasswordAuthenticationToken staff() {
        return actor(staffId, "STAFF");
    }

    private static UsernamePasswordAuthenticationToken actor(UUID id, String role) {
        return new UsernamePasswordAuthenticationToken(id.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private static ManualInvoicePaymentService.Request request(long amount, UUID key, UUID approvalId) {
        return new ManualInvoicePaymentService.Request(amount, ManualInvoicePaymentService.Method.CASH,
                " receipt ", key, approvalId);
    }

    private static void assertStatus(int status, org.junit.jupiter.api.function.Executable action) {
        assertEquals(status, assertThrows(ResponseStatusException.class, action).getStatusCode().value());
    }
}
