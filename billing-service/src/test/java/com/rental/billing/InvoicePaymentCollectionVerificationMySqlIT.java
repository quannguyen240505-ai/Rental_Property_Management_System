package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import com.rental.billing.dto.InvoiceLineRequest;
import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.entity.InvoiceLineType;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.service.InvoicePaymentCollectionService;
import com.rental.billing.service.InvoicePaymentCollectionVerificationService;
import com.rental.billing.service.InvoicePaymentReservationService;
import com.rental.billing.service.ManualInvoicePaymentService;
import com.rental.billing.service.OnlineInvoicePaymentService;
import com.rental.billing.service.PartialPaymentApprovalService;
import com.rental.billing.service.PaymentExtensionService;
import com.rental.billing.repository.InvoiceRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.server.ResponseStatusException;

class InvoicePaymentCollectionVerificationMySqlIT extends MySqlIntegrationTestSupport {
    @Autowired private InvoicePaymentCollectionService collections;
    @Autowired private InvoicePaymentCollectionVerificationService verification;
    @Autowired private ManualInvoicePaymentService manual;
    @Autowired private PartialPaymentApprovalService approvals;
    @Autowired private PaymentExtensionService extensions;
    @Autowired private InvoicePaymentReservationService reservations;
    @Autowired private OnlineInvoicePaymentService online;
    @MockitoSpyBean private InvoiceRepository invoiceRepository;
    @PersistenceContext private EntityManager entityManager;

    private final UUID staffId = UUID.randomUUID();
    private final UUID tenantId = UUID.randomUUID();
    private final Set<UUID> onlineEventIds = new java.util.HashSet<>();
    private final Set<UUID> onlineTransactionIds = new java.util.HashSet<>();
    private final Set<String> fixturePropertyIds = new java.util.HashSet<>();
    private final Set<UUID> otherPropertyInvoiceIds = new java.util.HashSet<>();
    private UUID invoiceId;

    @BeforeEach
    void seedInvoice() {
        invoiceId = createInvoice();
        when(meterPropertyVerifier.assignedProperties()).thenReturn(List.of(propertyId));
        fixturePropertyIds.add(propertyId);
    }

    @AfterEach
    void cleanupVerificationRows() {
        if (jdbc == null || propertyId == null) return;
        for (String fixturePropertyId : fixturePropertyIds) {
            jdbc.update("DELETE FROM invoice_payment_collections WHERE property_id = ?", fixturePropertyId);
        }
        for (UUID transactionId : onlineTransactionIds) {
            jdbc.update("UPDATE billing_online_payment_decisions SET application_id=NULL WHERE payment_transaction_id=?",
                    transactionId.toString());
            jdbc.update("DELETE FROM billing_online_payment_decisions WHERE payment_transaction_id=?", transactionId.toString());
        }
        for (UUID eventId : onlineEventIds) {
            jdbc.update("DELETE FROM billing_online_payment_reconciliation WHERE event_id=?", eventId.toString());
            jdbc.update("DELETE FROM billing_online_payment_events WHERE event_id=?", eventId.toString());
        }
        for (UUID otherInvoiceId : otherPropertyInvoiceIds) {
            deleteInvoiceNotifications(otherInvoiceId);
            jdbc.update("DELETE FROM invoice_payment_collections WHERE invoice_id=?", otherInvoiceId.toString());
            jdbc.update("DELETE FROM payment_applications WHERE invoice_id=?", otherInvoiceId.toString());
            jdbc.update("DELETE FROM partial_payment_approvals WHERE invoice_id=?", otherInvoiceId.toString());
            jdbc.update("DELETE FROM invoice_lines WHERE invoice_id=?", otherInvoiceId.toString());
            jdbc.update("DELETE FROM invoices WHERE id=?", otherInvoiceId.toString());
        }
    }

    @Test
    void ownerListsAndAppliesFullCollectionOnceAndSameKeyRetryReturnsPriorDecision() {
        var receipt = record(100, null, staffId, "full-receipt");
        assertEquals(0, notificationCount(invoiceId, "PAYMENT_SUCCEEDED"));
        var listed = verification.list(invoiceId, owner);
        assertEquals(1, listed.size());
        assertEquals(receipt.id(), listed.getFirst().id());
        assertEquals(staffId, listed.getFirst().staffUserId());
        assertEquals("full-receipt", listed.getFirst().reference());

        UUID decisionKey = UUID.randomUUID();
        var first = verification.verify(invoiceId, receipt.id(), new InvoicePaymentCollectionVerificationService.VerificationRequest(decisionKey), owner);
        var retry = verification.verify(invoiceId, receipt.id(), new InvoicePaymentCollectionVerificationService.VerificationRequest(decisionKey), owner);
        assertEquals(first, retry);
        assertEquals("APPLIED", first.status());
        assertNotNull(first.paymentApplicationId());
        assertEquals(1, ledgerCount());
        assertEquals(first.paymentApplicationId().toString(), jdbc.queryForObject(
                "SELECT payment_application_id FROM invoice_payment_collections WHERE id=?", String.class, receipt.id().toString()));
        assertEquals(100L, invoices.findById(invoiceId, owner).paidAmount());
        assertEquals(InvoiceStatus.PAID, invoices.findById(invoiceId, owner).status());
        assertEquals(1, notificationCount(invoiceId, "PAYMENT_SUCCEEDED"));
    }

    @Test
    void businessOwnerCanVerifyAcrossPropertiesWhileStaffScopeRemainsAssigned() {
        String otherPropertyId = UUID.randomUUID().toString();
        UUID otherInvoiceId = createInvoice(otherPropertyId);
        otherPropertyInvoiceIds.add(otherInvoiceId);
        fixturePropertyIds.add(otherPropertyId);
        when(meterPropertyVerifier.assignedProperties()).thenReturn(List.of(propertyId, otherPropertyId));
        var receipt = record(otherInvoiceId, 100, null, staffId, "other-property-receipt");

        assertEquals(receipt.id(), verification.list(otherInvoiceId, owner).getFirst().id());
        assertEquals("APPLIED", verification.verify(otherInvoiceId, receipt.id(), verificationRequest(), owner).status());
        assertEquals(100L, invoices.findById(otherInvoiceId, owner).paidAmount());

        var outsideStaff = actor(staffId, "STAFF");
        when(meterPropertyVerifier.assignedProperties()).thenReturn(List.of(propertyId));
        assertStatus(HttpStatus.FORBIDDEN.value(), () -> collections.record(otherInvoiceId,
                new ManualInvoicePaymentService.Request(100L, ManualInvoicePaymentService.Method.CASH,
                        "unassigned-staff", UUID.randomUUID()), outsideStaff));
    }

    @Test
    void staffTenantAndCustomerCannotListOrVerify() {
        var receipt = record(100, null, staffId, "role-receipt");
        assertTrue(verification.list(invoiceId, actor(UUID.randomUUID(), "STAFF")).isEmpty());
        for (String role : List.of("TENANT", "CUSTOMER")) {
            var actor = actor(UUID.randomUUID(), role);
            assertStatus(HttpStatus.FORBIDDEN.value(), () -> verification.list(invoiceId, actor));
            assertStatus(HttpStatus.FORBIDDEN.value(), () -> verification.verify(invoiceId, receipt.id(),
                    verificationRequest(), actor));
        }
        assertEquals("PENDING_OWNER_VERIFICATION", collectionStatus(receipt.id()));
    }

    @Test
    void staffHistoryIsFilteredByInvoiceAndAuthenticatedStaffAfterCurrentAssignmentCheck() {
        UUID otherStaffId = UUID.randomUUID();
        var own = record(100, null, staffId, "staff-own-history");
        var coworker = record(100, null, otherStaffId, "coworker-history");
        UUID otherInvoice = createInvoice(propertyId);
        otherPropertyInvoiceIds.add(otherInvoice);
        var anotherInvoiceReceipt = record(otherInvoice, 100, null, staffId, "other-invoice-history");
        String outsideProperty = UUID.randomUUID().toString();
        UUID outsideInvoice = createInvoice(outsideProperty);
        otherPropertyInvoiceIds.add(outsideInvoice);
        fixturePropertyIds.add(outsideProperty);
        when(meterPropertyVerifier.assignedProperties()).thenReturn(List.of(outsideProperty));
        record(outsideInvoice, 100, null, staffId, "outside-property-history");
        when(meterPropertyVerifier.assignedProperties()).thenReturn(List.of(propertyId));

        var staffRows = verification.list(invoiceId, actor(staffId, "STAFF"));
        assertEquals(List.of(own.id()), staffRows.stream().map(InvoicePaymentCollectionVerificationService.CollectionView::id).toList());
        assertFalse(staffRows.stream().anyMatch(row -> row.id().equals(coworker.id())));
        assertEquals(List.of(anotherInvoiceReceipt.id()), verification.list(otherInvoice, actor(staffId, "STAFF"))
                .stream().map(InvoicePaymentCollectionVerificationService.CollectionView::id).toList());
        assertStatus(HttpStatus.FORBIDDEN.value(), () -> verification.list(outsideInvoice, actor(staffId, "STAFF")));
        assertEquals(2, verification.list(invoiceId, owner).size());

        // Revoked assignment and unavailable Property context fail closed, even for old records.
        when(meterPropertyVerifier.assignedProperties()).thenReturn(List.of());
        assertStatus(HttpStatus.FORBIDDEN.value(), () -> verification.list(invoiceId, actor(staffId, "STAFF")));
        when(meterPropertyVerifier.assignedProperties()).thenThrow(
                new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PROPERTY_CONTEXT_UNAVAILABLE"));
        assertStatus(HttpStatus.SERVICE_UNAVAILABLE.value(), () -> verification.list(invoiceId, actor(staffId, "STAFF")));
    }

    @Test
    void collectorCannotVerifyOwnCollection() {
        UUID ownerUserId = UUID.fromString(owner.getName());
        var receipt = record(100, null, ownerUserId, "self-receipt");
        assertStatus(HttpStatus.FORBIDDEN.value(), () -> verification.verify(invoiceId, receipt.id(),
                verificationRequest(), owner));
        assertEquals("PENDING_OWNER_VERIFICATION", collectionStatus(receipt.id()));
        assertEquals(0, ledgerCount());
    }

    @Test
    void partialApprovalCannotBeAppliedWithoutActualReceiptTimeEvidence() {
        UUID approvalId = approve(30);
        var receipt = record(30, approvalId, staffId, "partial-receipt");
        var result = verification.verify(invoiceId, receipt.id(), verificationRequest(), owner);
        assertEquals("RECONCILIATION_REQUIRED", result.status());
        assertEquals("ACTUAL_RECEIPT_TIME_UNPROVEN", result.discrepancyCode());
        assertEquals(0, ledgerCount());
        assertEquals(0L, invoices.findById(invoiceId, owner).paidAmount());
        assertEquals(PartialPaymentApprovalService.Status.AVAILABLE,
                approvals.list(invoiceId, owner).getFirst().status());
    }

    @Test
    void approvalUsedAfterReceiptCannotBeConsumedAgainByVerification() {
        UUID approvalId = approve(30);
        var receipt = record(30, approvalId, staffId, "approval-used-after-intake");
        manual.apply(invoiceId, new ManualInvoicePaymentService.Request(30L,
                ManualInvoicePaymentService.Method.BANK_TRANSFER, "owner-applied-approved-partial", UUID.randomUUID(), approvalId), owner);
        var result = verification.verify(invoiceId, receipt.id(), verificationRequest(), owner);
        assertEquals("RECONCILIATION_REQUIRED", result.status());
        assertEquals("PARTIAL_PAYMENT_APPROVAL_ALREADY_USED", result.discrepancyCode());
        assertEquals(30L, invoices.findById(invoiceId, owner).paidAmount());
        assertEquals(1, ledgerCount());
        assertEquals(PartialPaymentApprovalService.Status.USED, approvals.list(invoiceId, owner).getFirst().status());
        assertNull(jdbc.queryForObject("SELECT payment_application_id FROM invoice_payment_collections WHERE id=?",
                String.class, receipt.id().toString()));
    }

    @Test
    void approvalCreatedAfterCollectionIsNotUsedToLegitimizeReceipt() {
        UUID approvalId = UUID.randomUUID();
        var receipt = record(30, approvalId, staffId, "late-approval-receipt");
        approveWithId(approvalId, 30);
        var result = verification.verify(invoiceId, receipt.id(), verificationRequest(), owner);
        assertEquals("RECONCILIATION_REQUIRED", result.status());
        assertNotEquals("APPLIED", result.status());
        assertEquals(0, ledgerCount());
        assertEquals("PARTIAL_PAYMENT_APPROVAL_NOT_MATCHED", collectionStatusDiscrepancy(receipt.id()));
    }

    @Test
    void intakeDiscrepancyAndNewlyPaidInvoiceArePreservedForReconciliation() {
        var receipt = record(100, null, staffId, "late-full-receipt");
        manual.apply(invoiceId, new ManualInvoicePaymentService.Request(100L,
                ManualInvoicePaymentService.Method.BANK_TRANSFER, "owner-paid-first", UUID.randomUUID()), owner);
        var result = verification.verify(invoiceId, receipt.id(), verificationRequest(), owner);
        assertEquals("RECONCILIATION_REQUIRED", result.status());
        assertEquals("INVOICE_ALREADY_SETTLED", result.discrepancyCode());
        assertEquals(100L, invoices.findById(invoiceId, owner).paidAmount());
        assertEquals(1, ledgerCount());
        assertNotNull(verification.list(invoiceId, owner).getFirst().reference());
    }

    @Test
    void twoConcurrentVerificationsApplyOneLedgerAndReturnTheSameDecision() throws Exception {
        var receipt = record(100, null, staffId, "concurrent-verify-receipt");
        UUID key = UUID.randomUUID();
        var start = new CountDownLatch(1);
        var first = workers.submit(() -> { await(start); return verification.verify(invoiceId, receipt.id(),
                new InvoicePaymentCollectionVerificationService.VerificationRequest(key), owner); });
        var second = workers.submit(() -> { await(start); return verification.verify(invoiceId, receipt.id(),
                new InvoicePaymentCollectionVerificationService.VerificationRequest(key), owner); });
        start.countDown();
        var left = first.get(15, TimeUnit.SECONDS);
        var right = second.get(15, TimeUnit.SECONDS);
        assertEquals(left, right);
        assertEquals("APPLIED", left.status());
        assertEquals(1, ledgerCount());
    }

    @Test
    void contradictoryDecisionKeyConflictsWithoutChangingAppliedLedger() {
        var receipt = record(100, null, staffId, "conflicting-decision-receipt");
        verification.verify(invoiceId, receipt.id(), verificationRequest(), owner);
        assertStatus(HttpStatus.CONFLICT.value(), () -> verification.verify(invoiceId, receipt.id(), verificationRequest(), owner));
        assertEquals(1, ledgerCount());
    }

    @Test
    void twoCollectionsUsingOneApprovalAreBothHeldForReconciliation() {
        UUID approvalId = approve(30);
        var first = record(30, approvalId, staffId, "shared-approval-one");
        var second = record(30, approvalId, staffId, "shared-approval-two");
        var one = verification.verify(invoiceId, first.id(), verificationRequest(), owner);
        var two = verification.verify(invoiceId, second.id(), verificationRequest(), owner);
        assertEquals("ACTUAL_RECEIPT_TIME_UNPROVEN", one.discrepancyCode());
        assertEquals("ACTUAL_RECEIPT_TIME_UNPROVEN", two.discrepancyCode());
        assertEquals(0, ledgerCount());
        assertEquals(PartialPaymentApprovalService.Status.AVAILABLE,
                approvals.list(invoiceId, owner).getFirst().status());
    }

    @Test
    void raceWithOwnerManualPaymentNeverOverappliesInvoice() throws Exception {
        var receipt = record(100, null, staffId, "staff-race-reference");
        var start = new CountDownLatch(1);
        var verifyFuture = workers.submit(() -> { await(start); return verification.verify(invoiceId, receipt.id(), verificationRequest(), owner); });
        var manualFuture = workers.submit(() -> { await(start); return manual.apply(invoiceId,
                new ManualInvoicePaymentService.Request(100L, ManualInvoicePaymentService.Method.CASH,
                        "owner-race-reference", UUID.randomUUID()), owner); });
        start.countDown();
        var decision = verifyFuture.get(15, TimeUnit.SECONDS);
        try { manualFuture.get(15, TimeUnit.SECONDS); }
        catch (ExecutionException expectedConflict) {
            assertInstanceOf(ResponseStatusException.class, expectedConflict.getCause());
        }
        assertEquals(100L, invoices.findById(invoiceId, owner).paidAmount());
        assertEquals(1, ledgerCount());
        assertTrue(Set.of("APPLIED", "RECONCILIATION_REQUIRED").contains(decision.status()));
    }

    @Test
    void activeOnlineReservationHoldsReceiptWithoutReleasingReservation() {
        var event = prepareOnlinePayment();
        var receipt = record(100, null, staffId, "reservation-race-receipt");
        var result = verification.verify(invoiceId, receipt.id(), verificationRequest(), owner);
        assertEquals("RECONCILIATION_REQUIRED", result.status());
        assertEquals("ONLINE_RESERVATION_ACTIVE", result.discrepancyCode());
        assertEquals("CHECKOUT_STARTED", reservationStatus(event.paymentTransactionId()));
        assertEquals(0, ledgerCount());
        assertEquals(0L, invoices.findById(invoiceId, owner).paidAmount());
    }

    @Test
    void onlineLedgerRaceKeepsStaffReceiptAndAppliesOnlineOnce() throws Exception {
        var event = prepareOnlinePayment();
        var receipt = record(100, null, staffId, "online-ledger-race-receipt");
        var start = new CountDownLatch(1);
        var verifyFuture = workers.submit(() -> { await(start); return verification.verify(invoiceId, receipt.id(), verificationRequest(), owner); });
        var onlineFuture = workers.submit(() -> { await(start); return online.applyVerified(event); });
        start.countDown();
        var decision = verifyFuture.get(15, TimeUnit.SECONDS);
        var onlineDecision = onlineFuture.get(15, TimeUnit.SECONDS);
        assertNotNull(onlineDecision.ack());
        assertEquals("RECONCILIATION_REQUIRED", decision.status());
        assertTrue(Set.of("ONLINE_RESERVATION_ACTIVE", "INVOICE_ALREADY_SETTLED").contains(decision.discrepancyCode()));
        assertEquals("APPLIED", reservationStatus(event.paymentTransactionId()));
        assertTrue(online.findAck(event.eventId()).isPresent());
        assertEquals(100L, invoices.findById(invoiceId, owner).paidAmount());
        assertEquals(1, ledgerCount());
        assertEquals(1, collectionCount());
        assertEquals("online-ledger-race-receipt", verification.list(invoiceId, owner).getFirst().reference());
    }

    @Test
    void verificationLocksInvoiceBeforeOnlineLedger() throws Exception {
        approve(30);
        var event = prepareOnlinePayment();
        var receipt = record(100, null, staffId, "verification-first-online-race");
        var locked = new CountDownLatch(1);
        var contender = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        installLockHook(locked, contender, release);
        var verificationFuture = workers.submit(() -> verification.verify(invoiceId, receipt.id(), verificationRequest(), owner));
        java.util.concurrent.Future<OnlineInvoicePaymentService.Decision> onlineFuture = null;
        try {
            assertTrue(locked.await(10, TimeUnit.SECONDS), "Verification did not acquire the invoice lock");
            onlineFuture = workers.submit(() -> online.applyVerified(event));
            assertTrue(contender.await(10, TimeUnit.SECONDS), "Online ledger did not attempt the locked invoice");
            assertFalse(onlineFuture.isDone(), "Online ledger should wait for verification's invoice lock");
        } finally {
            release.countDown();
        }
        var decision = verificationFuture.get(15, TimeUnit.SECONDS);
        assertNotNull(onlineFuture);
        var onlineDecision = onlineFuture.get(15, TimeUnit.SECONDS);
        assertEquals("RECONCILIATION_REQUIRED", decision.status());
        assertEquals("ONLINE_RESERVATION_ACTIVE", decision.discrepancyCode());
        assertNotNull(onlineDecision.ack());
        assertEquals(100L, invoices.findById(invoiceId, owner).paidAmount());
        assertEquals(1, ledgerCount());
        assertEquals("APPLIED", reservationStatus(event.paymentTransactionId()));
        assertTrue(online.findAck(event.eventId()).isPresent());
        assertEquals(PartialPaymentApprovalService.Status.AVAILABLE, approvals.list(invoiceId, owner).getFirst().status());
        assertEquals("verification-first-online-race", verification.list(invoiceId, owner).getFirst().reference());
    }

    @Test
    void onlineLedgerLocksInvoiceBeforeVerification() throws Exception {
        approve(30);
        var event = prepareOnlinePayment();
        var receipt = record(100, null, staffId, "online-first-verification-race");
        var locked = new CountDownLatch(1);
        var contender = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        installLockHook(locked, contender, release);
        var onlineFuture = workers.submit(() -> online.applyVerified(event));
        java.util.concurrent.Future<InvoicePaymentCollectionVerificationService.VerificationResult> verificationFuture = null;
        try {
            assertTrue(locked.await(10, TimeUnit.SECONDS), "Online ledger did not acquire the invoice lock");
            verificationFuture = workers.submit(() -> verification.verify(invoiceId, receipt.id(), verificationRequest(), owner));
            assertTrue(contender.await(10, TimeUnit.SECONDS), "Verification did not attempt the locked invoice");
            assertFalse(verificationFuture.isDone(), "Verification should wait for online ledger's invoice lock");
        } finally {
            release.countDown();
        }
        var onlineDecision = onlineFuture.get(15, TimeUnit.SECONDS);
        assertNotNull(verificationFuture);
        var decision = verificationFuture.get(15, TimeUnit.SECONDS);
        assertNotNull(onlineDecision.ack());
        assertEquals("RECONCILIATION_REQUIRED", decision.status());
        assertEquals("INVOICE_ALREADY_SETTLED", decision.discrepancyCode());
        assertEquals("ONLINE_RESERVATION_ACTIVE", jdbc.queryForObject(
                "SELECT discrepancy_code FROM invoice_payment_collections WHERE id=?", String.class, receipt.id().toString()));
        assertEquals(100L, invoices.findById(invoiceId, owner).paidAmount());
        assertEquals(1, ledgerCount());
        assertEquals("APPLIED", reservationStatus(event.paymentTransactionId()));
        assertTrue(online.findAck(event.eventId()).isPresent());
        assertEquals(PartialPaymentApprovalService.Status.AVAILABLE, approvals.list(invoiceId, owner).getFirst().status());
        assertEquals("online-first-verification-race", verification.list(invoiceId, owner).getFirst().reference());
    }

    @Test
    void fullPaymentClosesPendingExtensionButPartialEvidenceLeavesItPending() {
        LocalDate currentDue = invoices.findById(invoiceId, owner).dueDate();
        var extension = extensions.request(invoiceId, "Need a few more days", currentDue.plusDays(1), actor(tenantId, "TENANT"));
        UUID approval = approve(30);
        var partial = record(30, approval, staffId, "partial-extension-receipt");
        var partialDecision = verification.verify(invoiceId, partial.id(), verificationRequest(), owner);
        assertEquals("ACTUAL_RECEIPT_TIME_UNPROVEN", partialDecision.discrepancyCode());
        assertEquals(PaymentExtensionService.Status.PENDING, extensions.history(invoiceId, actor(tenantId, "TENANT")).getFirst().status());
        var full = record(100, null, staffId, "full-extension-receipt");
        assertEquals("APPLIED", verification.verify(invoiceId, full.id(), verificationRequest(), owner).status());
        assertEquals(PaymentExtensionService.Status.CLOSED_PAID,
                extensions.history(invoiceId, actor(tenantId, "TENANT")).getFirst().status());
    }

    @Test
    void databaseFailureRollsBackLedgerInvoiceAndCollectionDecision() {
        var receipt = record(100, null, staffId, "rollback-receipt");
        jdbc.execute("""
                CREATE TRIGGER it_fail_collection_update BEFORE UPDATE ON invoice_payment_collections
                FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'test-only collection update failure'
                """);
        try {
            assertThrows(RuntimeException.class,
                    () -> verification.verify(invoiceId, receipt.id(), verificationRequest(), owner));
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS it_fail_collection_update");
        }
        assertEquals(0, ledgerCount());
        assertEquals(0L, invoices.findById(invoiceId, owner).paidAmount());
        assertEquals("PENDING_OWNER_VERIFICATION", collectionStatus(receipt.id()));
    }

    private InvoicePaymentCollectionService.Collection record(long amount, UUID approvalId, UUID staffUserId, String reference) {
        return record(invoiceId, amount, approvalId, staffUserId, reference);
    }

    private InvoicePaymentCollectionService.Collection record(UUID forInvoice, long amount, UUID approvalId,
            UUID staffUserId, String reference) {
        return collections.record(forInvoice, new ManualInvoicePaymentService.Request(amount,
                ManualInvoicePaymentService.Method.CASH, reference, UUID.randomUUID(), approvalId), actor(staffUserId, "STAFF"));
    }

    private UUID approve(long amount) {
        return approveWithId(UUID.randomUUID(), amount);
    }

    private UUID approveWithId(UUID id, long amount) {
        return approvals.approve(invoiceId, id,
                new PartialPaymentApprovalService.Request(amount, "Approved before collection"), owner).id();
    }

    private UUID createInvoice() {
        return createInvoice(propertyId);
    }

    private UUID createInvoice(String forPropertyId) {
        var request = new InvoiceRequest(UUID.fromString(forPropertyId), UUID.randomUUID(), UUID.randomUUID(), tenantId,
                "2026-12", List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "Rent", BigDecimal.ONE, 100L)));
        UUID id = UUID.fromString(seedHistoricalDraft(request, owner).id());
        issueHistoricalFixture(id, owner);
        return id;
    }

    private OnlineInvoicePaymentService.PaymentSucceeded prepareOnlinePayment() {
        UUID transactionId = UUID.randomUUID();
        onlineTransactionIds.add(transactionId);
        var reservation = reservations.reserve(new InvoicePaymentReservationService.Request(
                invoiceId, transactionId, tenantId, 100, "VND"));
        assertEquals(InvoicePaymentReservationService.Status.RESERVED, reservation.status());
        assertEquals(InvoicePaymentReservationService.Status.CHECKOUT_STARTED,
                reservations.prepareCheckout(transactionId, reservation.reservationId()).status());
        UUID eventId = UUID.randomUUID();
        onlineEventIds.add(eventId);
        return new OnlineInvoicePaymentService.PaymentSucceeded(eventId, "PaymentSucceeded", 1, transactionId,
                invoiceId, UUID.fromString(propertyId), reservation.reservationId(), 100, "VND", "PAYOS", 1000,
                UUID.randomUUID().toString().replace("-", ""), "online-race-reference", Instant.now());
    }

    private void installLockHook(CountDownLatch locked, CountDownLatch contender, CountDownLatch release) {
        var attempts = new AtomicInteger();
        doAnswer(invocation -> {
            int attempt = attempts.incrementAndGet();
            if (attempt > 1) contender.countDown();
            var result = entityManager.createQuery("select i from Invoice i where i.id = :id",
                            com.rental.billing.entity.Invoice.class)
                    .setParameter("id", invocation.getArgument(0, String.class))
                    .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                    .getResultStream().findFirst();
            if (attempt == 1) {
                locked.countDown();
                await(release);
            }
            return result;
        }).when(invoiceRepository).findByIdForUpdate(invoiceId.toString());
    }

    private InvoicePaymentCollectionVerificationService.VerificationRequest verificationRequest() {
        return new InvoicePaymentCollectionVerificationService.VerificationRequest(UUID.randomUUID());
    }

    private String collectionStatus(UUID id) {
        return jdbc.queryForObject("SELECT status FROM invoice_payment_collections WHERE id=?", String.class, id.toString());
    }

    private String collectionStatusDiscrepancy(UUID id) {
        return jdbc.queryForObject("SELECT discrepancy_code FROM invoice_payment_collections WHERE id=?", String.class, id.toString());
    }

    private String reservationStatus(UUID transactionId) {
        return jdbc.queryForObject("SELECT status FROM invoice_payment_reservations WHERE payment_transaction_id=?",
                String.class, transactionId.toString());
    }

    private int ledgerCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?", Integer.class, invoiceId.toString());
    }

    private int collectionCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM invoice_payment_collections WHERE invoice_id=?", Integer.class, invoiceId.toString());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Race start latch timed out");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Race test interrupted", ex);
        }
    }

    private static UsernamePasswordAuthenticationToken actor(UUID id, String role) {
        return new UsernamePasswordAuthenticationToken(id.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private static void assertStatus(int status, org.junit.jupiter.api.function.Executable action) {
        assertEquals(status, assertThrows(ResponseStatusException.class, action).getStatusCode().value());
    }
}
