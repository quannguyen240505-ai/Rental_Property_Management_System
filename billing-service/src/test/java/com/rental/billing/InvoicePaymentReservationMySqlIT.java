package com.rental.billing;

import static com.rental.billing.service.InvoicePaymentReservationService.Status.*;
import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.rental.billing.dto.InvoiceLineRequest;
import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.entity.InvoiceLineType;
import com.rental.billing.service.InvoicePaymentReservationService;
import com.rental.billing.service.InvoicePaymentReservationService.Request;
import com.rental.billing.service.InvoicePaymentReservationService.Reservation;
import com.rental.billing.service.InvoicePaymentReservationService.TerminalStatus;
import com.rental.billing.service.InvoicePaymentReservationService.VerifiedClosure;
import com.rental.billing.service.ManualInvoicePaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.web.server.ResponseStatusException;

class InvoicePaymentReservationMySqlIT extends MySqlIntegrationTestSupport {
    @Autowired InvoicePaymentReservationService reservations;
    @Autowired ManualInvoicePaymentService manual;
    private UUID invoice;
    private UUID tenant;

    @BeforeEach
    void fixture() {
        tenant = UUID.randomUUID();
        invoice = UUID.fromString(seedHistoricalDraft(new InvoiceRequest(UUID.fromString(propertyId),
                UUID.fromString(roomId), UUID.randomUUID(), tenant, "2026-12",
                List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "IT rent", BigDecimal.ONE, 1000L))), owner).id());
    }

    @Test
    void locksCurrentBalanceAndReplaysTheExactReservation() {
        var draft = reservations.reserve(request(1000));
        assertEquals(REJECTED, draft.status());
        assertEquals("INVOICE_NOT_PAYABLE", draft.resolutionReason());
        issueHistoricalFixture(invoice, owner);
        assertEquals(draft, reservations.reserve(draft.request()));
        var wrongTenant = new Request(invoice, UUID.randomUUID(), UUID.randomUUID(), 1000, "VND");
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> reservations.reserve(wrongTenant)).getStatusCode().value());
        assertTrue(reservations.find(wrongTenant.paymentTransactionId()).isEmpty());
        for (long wrongAmount : List.of(999L, 1001L)) {
            assertEquals("PAYMENT_AMOUNT_MUST_MATCH_OUTSTANDING",
                    reservations.reserve(request(wrongAmount)).resolutionReason());
        }
        var accepted = reservations.reserve(request(1000));
        assertEquals(RESERVED, accepted.status());
        assertEquals(1000, accepted.reservedAmount());
        assertEquals(accepted, reservations.reserve(accepted.request()));
        assertEquals(accepted, reservations.find(accepted.request().paymentTransactionId()).orElseThrow());
        var mismatch = new Request(invoice, accepted.request().paymentTransactionId(), tenant, 999, "VND");
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> reservations.reserve(mismatch)).getStatusCode().value());
        assertEquals(0, ledgerCount());
        assertEquals(1000, invoices.findById(invoice, owner).outstandingAmount());
    }

    @Test
    void cancelledInvoiceCannotBeReserved() {
        invoices.cancel(invoice, "incorrect fixture", owner);
        assertEquals("INVOICE_NOT_PAYABLE", reservations.reserve(request(1000)).resolutionReason());
    }

    @Test
    void concurrentCheckoutsAndDirectInsertsCannotCreateTwoActiveReservations() throws Exception {
        issueHistoricalFixture(invoice, owner);
        var results = race(() -> reservations.reserve(request(1000)), () -> reservations.reserve(request(1000)));
        assertEquals(1, results.stream().filter(row -> row.status() == RESERVED).count());
        assertEquals(1, results.stream().filter(row -> row.status() == REJECTED && row.reservedAmount() == 0).count());
        var winner = results.stream().filter(row -> row.status() == RESERVED).findFirst().orElseThrow();
        assertThrows(DuplicateKeyException.class, () -> insertDirect(invoice, UUID.randomUUID()));
        UUID otherInvoice = UUID.fromString(seedHistoricalDraft(new InvoiceRequest(UUID.fromString(propertyId),
                UUID.fromString(roomId), UUID.randomUUID(), tenant, "2026-12",
                List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "other", BigDecimal.ONE, 1000L))), owner).id());
        issueHistoricalFixture(otherInvoice, owner);
        assertThrows(DuplicateKeyException.class, () -> insertDirect(otherInvoice, winner.request().paymentTransactionId()));
        assertEquals(1, count("SELECT COUNT(*) FROM invoice_payment_reservations WHERE active_invoice_id=?", invoice.toString()));
        assertEquals(0, ledgerCount());
    }

    @Test
    void manualAndReservationRaceNeverPostBothAndKeepsDeferredEvidence() throws Exception {
        issueHistoricalFixture(invoice, owner);
        var approval = approvals.approve(invoice, UUID.randomUUID(),
                new com.rental.billing.service.PartialPaymentApprovalService.Request(300L, "Test agreement"), owner);
        var manualRequest = new ManualInvoicePaymentService.Request(300L, ManualInvoicePaymentService.Method.BANK_TRANSFER,
                "approved-reservation-race", UUID.randomUUID(), approval.id());
        var results = race(() -> reservations.reserve(request(1000)).status().name(), () -> {
            try {
                manual.apply(invoice, manualRequest, owner);
                return "APPLIED";
            } catch (ResponseStatusException ex) {
                return ex.getReason();
            }
        });
        if (results.getFirst().equals(RESERVED.name())) {
            assertEquals("MANUAL_PAYMENT_RECONCILIATION_REQUIRED", results.getLast());
            assertEquals(0, ledgerCount());
            assertEquals(1000, invoices.findById(invoice, owner).outstandingAmount());
            assertEvidence(manualRequest);
        } else {
            assertEquals(List.of(REJECTED.name(), "APPLIED"), results);
            assertEquals(1, ledgerCount());
            assertEquals(700, invoices.findById(invoice, owner).outstandingAmount());
        }
    }

    @Autowired com.rental.billing.service.PartialPaymentApprovalService approvals;

    @Test
    void existingReservationBlocksLedgerAndRetainsEvidenceExactlyOnce() {
        issueHistoricalFixture(invoice, owner);
        reservations.reserve(request(1000));
        var manualRequest = manualRequest(200);
        for (int i = 0; i < 2; i++) {
            assertEquals("MANUAL_PAYMENT_RECONCILIATION_REQUIRED", assertThrows(ResponseStatusException.class,
                    () -> manual.apply(invoice, manualRequest, owner)).getReason());
        }
        assertEquals("MANUAL_PAYMENT_RECONCILIATION_REQUIRED", assertThrows(ResponseStatusException.class,
                () -> manual.findApplied(invoice, manualRequest.idempotencyKey(), owner)).getReason());
        assertEvidence(manualRequest);
        var retryWithNewKey = new ManualInvoicePaymentService.Request(manualRequest.amount(),
                manualRequest.paymentMethod(), manualRequest.reference(), UUID.randomUUID());
        assertEquals("MANUAL_PAYMENT_RECONCILIATION_REQUIRED", assertThrows(ResponseStatusException.class,
                () -> manual.apply(invoice, retryWithNewKey, owner)).getReason());
        assertEquals(0, ledgerCount());
    }

    @Test
    void manualFirstRechecksRemainingAmountAndPaidCannotReserve() {
        issueHistoricalFixture(invoice, owner);
        seedHistoricalManualPayment(invoice, 300, "BANK_TRANSFER", "historical-partial");
        assertEquals(REJECTED, reservations.reserve(request(1000)).status());
        var remaining = reservations.reserve(request(700));
        assertEquals(700, remaining.reservedAmount());
        assertEquals(1, ledgerCount());
        reservations.releaseBeforeCheckout(remaining.request().paymentTransactionId(), remaining.reservationId());
        manual.apply(invoice, manualRequest(700), owner);
        assertEquals("INVOICE_NOT_PAYABLE", reservations.reserve(request(1)).resolutionReason());
        var extra = manualRequest(50);
        assertThrows(ResponseStatusException.class, () -> manual.apply(invoice, extra, owner));
        assertEvidence(extra);
        assertEquals(2, ledgerCount());
        assertEquals(0, invoices.findById(invoice, owner).outstandingAmount());
    }

    @Test
    void releasesOnlyBeforePrepareOrWithMatchingTerminalZeroFundsEvidence() {
        issueHistoricalFixture(invoice, owner);
        var initial = reservations.reserve(request(1000));
        var released = reservations.releaseBeforeCheckout(initial.request().paymentTransactionId(), initial.reservationId());
        assertEquals(RELEASED, released.status());
        assertEquals("NO_PROVIDER_ATTEMPT", released.resolutionReason());
        assertNotNull(released.resolvedAt());
        assertEquals(released, reservations.prepareCheckout(initial.request().paymentTransactionId(), initial.reservationId()));
        var started = reservations.reserve(request(1000));
        UUID tx = started.request().paymentTransactionId();
        UUID id = started.reservationId();
        assertEquals(CHECKOUT_STARTED, reservations.prepareCheckout(tx, id).status());
        assertThrows(ResponseStatusException.class, () -> reservations.releaseBeforeCheckout(tx, id));
        assertThrows(ResponseStatusException.class, () -> reservations.releaseAfterVerifiedClosure(tx, id, null));
        assertThrows(ResponseStatusException.class, () -> reservations.releaseAfterVerifiedClosure(tx, id,
                new VerifiedClosure(tx, TerminalStatus.CANCELLED, 1, "synthetic-inquiry")));
        assertThrows(ResponseStatusException.class, () -> reservations.releaseAfterVerifiedClosure(tx, id,
                new VerifiedClosure(UUID.randomUUID(), TerminalStatus.CANCELLED, 0, "synthetic-inquiry")));
        assertEquals(CHECKOUT_STARTED, reservations.find(tx).orElseThrow().status());
        var closure = new VerifiedClosure(tx, TerminalStatus.CANCELLED, 0, "synthetic-inquiry");
        var verified = reservations.releaseAfterVerifiedClosure(tx, id, closure);
        assertEquals("VERIFIED_ZERO_FUNDS_CANCELLED", verified.resolutionReason());
        assertNotNull(verified.resolvedAt());
        assertEquals(verified, reservations.releaseAfterVerifiedClosure(tx, id, closure));
        assertEquals("synthetic-inquiry", jdbc.queryForObject("""
                SELECT resolution_evidence_reference FROM invoice_payment_reservations WHERE id = ?
                """, String.class, id.toString()));
        assertEquals(RESERVED, reservations.reserve(request(1000)).status());
        assertEquals(0, ledgerCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void prepareAndReleaseAreSerializedOnTheSameInvoice(boolean prepareFirst) throws Exception {
        issueHistoricalFixture(invoice, owner);
        var initial = reservations.reserve(request(1000));
        UUID tx = initial.request().paymentTransactionId();
        UUID id = initial.reservationId();
        var firstTransition = new CountDownLatch(1);
        var commitFirst = new CountDownLatch(1);
        var secondEntered = new CountDownLatch(1);
        var first = workers.submit(() -> newTransaction().execute(status -> {
            var result = prepareFirst ? reservations.prepareCheckout(tx, id) : reservations.releaseBeforeCheckout(tx, id);
            firstTransition.countDown();
            awaitSignal(commitFirst);
            return result;
        }));
        try {
            awaitSignal(firstTransition);
            var second = workers.submit(() -> {
                secondEntered.countDown();
                try {
                    return prepareFirst ? reservations.releaseBeforeCheckout(tx, id).status().name()
                            : reservations.prepareCheckout(tx, id).status().name();
                } catch (ResponseStatusException ex) {
                    return ex.getReason();
                }
            });
            awaitSignal(secondEntered);
            assertThrows(TimeoutException.class, () -> second.get(250, TimeUnit.MILLISECONDS));
            commitFirst.countDown();
            var winner = first.get(15, TimeUnit.SECONDS);
            assertEquals(prepareFirst ? CHECKOUT_STARTED : RELEASED, winner.status());
            assertEquals(prepareFirst ? "RESERVATION_RELEASE_NOT_ALLOWED" : RELEASED.name(),
                    second.get(15, TimeUnit.SECONDS));
            assertEquals(winner, reservations.find(tx).orElseThrow());
        } finally {
            commitFirst.countDown();
        }
    }

    private void insertDirect(UUID invoiceId, UUID transaction) {
        jdbc.update("""
                INSERT INTO invoice_payment_reservations
                    (id, invoice_id, payment_transaction_id, tenant_user_id, requested_amount, currency, status)
                VALUES (?, ?, ?, ?, 1000, 'VND', 'RESERVED')
                """, UUID.randomUUID().toString(), invoiceId.toString(), transaction.toString(), tenant.toString());
    }

    private long ledgerCount() {
        return count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?", invoice.toString());
    }

    private void assertEvidence(ManualInvoicePaymentService.Request request) {
        assertEquals(1, count("""
                SELECT COUNT(*) FROM manual_payment_reconciliation
                WHERE invoice_id = ? AND idempotency_key = ? AND amount = ? AND payment_reference = ? AND status = 'OPEN'
                """, invoice.toString(), request.idempotencyKey().toString(), request.amount(), request.reference()));
    }

    private Request request(long amount) {
        return new Request(invoice, UUID.randomUUID(), tenant, amount, "VND");
    }

    private ManualInvoicePaymentService.Request manualRequest(long amount) {
        return new ManualInvoicePaymentService.Request(amount, ManualInvoicePaymentService.Method.BANK_TRANSFER,
                "fixture-" + UUID.randomUUID(), UUID.randomUUID());
    }

    private <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var left = workers.submit(() -> { ready.countDown(); awaitSignal(start); return first.call(); });
        var right = workers.submit(() -> { ready.countDown(); awaitSignal(start); return second.call(); });
        try {
            awaitSignal(ready);
        } finally {
            start.countDown();
        }
        return List.of(left.get(25, TimeUnit.SECONDS), right.get(25, TimeUnit.SECONDS));
    }
}
