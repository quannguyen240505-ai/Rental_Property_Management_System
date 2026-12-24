package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import com.rental.billing.service.InvoicePaymentReservationService;
import com.rental.billing.service.OnlineInvoicePaymentService.PaymentSucceeded;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

class PaymentInternalApiMySqlIT extends MySqlIntegrationTestSupport {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @Autowired WebApplicationContext webContext;
    MockMvc mvc;
    @Autowired InvoicePaymentReservationService reservations;
    private final Set<UUID> transactionIds = new HashSet<>();
    private final Set<UUID> eventIds = new HashSet<>();
    private UUID invoice;
    private UUID tenant;

    @BeforeEach
    void issueInvoice() {
        mvc = MockMvcBuilders.webAppContextSetup(webContext).build();
        tenant = UUID.randomUUID();
        invoice = createIssuedInvoice(tenant);
    }

    private UUID createIssuedInvoice(UUID tenantUserId) {
        var request = new InvoiceRequest(UUID.fromString(propertyId), UUID.fromString(roomId), UUID.randomUUID(),
                tenantUserId, "2026-12", List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "Internal API IT", BigDecimal.ONE, 1000L)));
        UUID created = UUID.fromString(seedHistoricalDraft(request, owner).id());
        issueHistoricalFixture(created, owner);
        return created;
    }

    @AfterEach
    void cleanupInternalEvents() {
        for (UUID tx : transactionIds) {
            jdbc.update("DELETE FROM billing_online_payment_reconciliation WHERE payment_transaction_id=?", tx.toString());
            jdbc.update("DELETE FROM billing_online_payment_events WHERE payment_transaction_id=?", tx.toString());
            jdbc.update("DELETE FROM billing_online_payment_decisions WHERE payment_transaction_id=?", tx.toString());
            jdbc.update("DELETE FROM payment_applications WHERE payment_transaction_id=?", tx.toString());
        }
        for (UUID event : eventIds) jdbc.update("DELETE FROM billing_online_payment_reconciliation WHERE event_id=?", event.toString());
    }

    @Test
    void reservationPutGetPrepareAndVerifiedReleaseAreIdempotent() throws Exception {
        UUID tx = transaction();
        String request = """
                {"invoiceId":"%s","tenantUserId":"%s","amount":1000,"currency":"VND"}
                """.formatted(invoice, tenant);
        MvcResult created = mvc.perform(put("/internal/payment-reservations/{id}", tx)
                        .contentType("application/json").content(request))
                .andExpect(status().isOk()).andReturn();
        String reservationId = JSON.readTree(created.getResponse().getContentAsString()).path("reservationId").asString();
        assertNotNull(reservationId);
        assertEquals("RESERVED", JSON.readTree(created.getResponse().getContentAsString()).path("status").asString());
        MvcResult retry = mvc.perform(put("/internal/payment-reservations/{id}", tx)
                        .contentType("application/json").content(request))
                .andExpect(status().isOk()).andReturn();
        assertEquals(reservationId, JSON.readTree(retry.getResponse().getContentAsString()).path("reservationId").asString());
        mvc.perform(get("/internal/payment-reservations/{id}", tx)).andExpect(status().isOk());

        String reservation = "\"" + reservationId + "\"";
        mvc.perform(post("/internal/payment-reservations/{id}/prepare", tx).contentType("application/json")
                        .content("""
                                {"reservationId":%s}
                                """.formatted(reservation)))
                .andExpect(status().isOk());
        String closure = """
                {"reservationId":"%s","paymentTransactionId":"%s","status":"CANCELLED",
                 "amountReceived":0,"evidenceReference":"verified-inquiry:case-%s"}
                """.formatted(reservationId, tx, tx);
        String first = release(tx, closure, 200).getResponse().getContentAsString();
        assertEquals(first, release(tx, closure, 200).getResponse().getContentAsString());
        assertEquals("RELEASED", reservations.find(tx).orElseThrow().status().name());
        assertEquals("VERIFIED_ZERO_FUNDS_CANCELLED", reservations.find(tx).orElseThrow().resolutionReason());
        assertEquals("verified-inquiry:case-" + tx, jdbc.queryForObject("""
                SELECT resolution_evidence_reference FROM invoice_payment_reservations WHERE id=?
                """, String.class, reservationId));
        assertEquals(1000, invoices.findById(invoice, owner).outstandingAmount());
        assertEquals(0, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?", invoice.toString()));
    }

    @Test
    void releasesBeforePrepareAndReplaysOriginalDecision() throws Exception {
        var tx = transaction();
        var reserved = reservations.reserve(new InvoicePaymentReservationService.Request(invoice, tx, tenant, 1000, "VND"));
        var id = reserved.reservationId();
        release(tx, closure(tx, id), 409);
        release(tx, noAttempt(UUID.randomUUID(), id), 409);
        release(tx, noAttempt(tx, UUID.randomUUID()), 409);
        release(tx, noAttempt(tx, id).replace("}", ",\"amountReceived\":0}"), 400);
        release(tx, noAttempt(tx, id).replace(id.toString(), ""), 400);

        String released = release(tx, noAttempt(tx, id), 200).getResponse().getContentAsString();
        var event = JSON.readTree(released);
        assertEquals("RELEASED", event.path("status").asString());
        assertEquals("NO_PROVIDER_ATTEMPT", event.path("resolutionReason").asString());
        assertFalse(event.path("resolvedAt").isNull());
        assertEquals(released, release(tx, noAttempt(tx, id), 200).getResponse().getContentAsString());
        assertNull(jdbc.queryForObject("""
                SELECT resolution_evidence_reference FROM invoice_payment_reservations WHERE id=?
                """, String.class, id.toString()));
        assertEquals(1000, invoices.findById(invoice, owner).outstandingAmount());
    }

    @Test
    void rejectsBothReleaseFormsOnRejectedOrAppliedReservation() throws Exception {
        var rejectedTx = transaction();
        var rejected = reservations.reserve(new InvoicePaymentReservationService.Request(invoice, rejectedTx, tenant, 1, "VND"));
        assertEquals(InvoicePaymentReservationService.Status.REJECTED, rejected.status());
        release(rejectedTx, noAttempt(rejectedTx, rejected.reservationId()), 409);
        release(rejectedTx, closure(rejectedTx, rejected.reservationId()), 409);
        assertEquals(rejected, reservations.find(rejectedTx).orElseThrow());

        var event = preparedEvent();
        assertEquals(200, postApply(JSON.writeValueAsString(event)));
        var applied = reservations.find(event.paymentTransactionId()).orElseThrow();
        assertEquals(InvoicePaymentReservationService.Status.APPLIED, applied.status());
        release(event.paymentTransactionId(), noAttempt(event.paymentTransactionId(), event.reservationId()), 409);
        release(event.paymentTransactionId(), closure(event.paymentTransactionId(), event.reservationId()), 409);
        assertEquals(applied, reservations.find(event.paymentTransactionId()).orElseThrow());
    }

    private MvcResult release(UUID tx, String body, int expectedStatus) throws Exception {
        return mvc.perform(post("/internal/payment-reservations/{id}/release", tx).contentType("application/json").content(body))
                .andExpect(status().is(expectedStatus)).andReturn();
    }

    private String noAttempt(UUID tx, UUID reservationId) {
        return JSON.writeValueAsString(java.util.Map.of("paymentTransactionId", tx, "reservationId", reservationId,
                "reason", "NO_PROVIDER_ATTEMPT"));
    }

    private String closure(UUID tx, UUID reservationId) {
        return """
                {"paymentTransactionId":"%s","reservationId":"%s","status":"EXPIRED",
                 "amountReceived":0,"evidenceReference":"verified-inquiry:case"}
                """.formatted(tx, reservationId);
    }

    @Test
    void releaseRejectsTimeoutMissingOrderAndNonzeroFundsWithoutUnlockingReservation() throws Exception {
        var prepared = createReservationAndPrepare();
        UUID tx = prepared.request().paymentTransactionId();
        var id = prepared.reservationId();
        release(tx, noAttempt(tx, id), 409);
        var unknownTx = UUID.randomUUID();
        release(unknownTx, closure(unknownTx, id), 404);
        var body = closure(tx, id);
        for (String statusName : List.of("TIMEOUT", "ORDER_NOT_FOUND", "LOST_RESPONSE")) {
            release(tx, body.replace("EXPIRED", statusName), 400);
        }
        for (String value : List.of("1", "0.1", "-0.1", "null")) {
            release(tx, body.replace("\"amountReceived\":0", "\"amountReceived\":" + value), 400);
        }
        release(tx, body.replace("\"amountReceived\":0,", ""), 400);
        release(tx, body.replace("verified-inquiry:case", " "), 400);
        release(tx, body.replace("verified-inquiry:case", "x".repeat(121)), 400);
        assertEquals(InvoicePaymentReservationService.Status.CHECKOUT_STARTED, reservations.find(tx).orElseThrow().status());
        assertEquals(1000, invoices.findById(invoice, owner).outstandingAmount());
    }

    @Test
    void applyRetryAndAckReadUseTheCommittedLedgerOnlyOnce() throws Exception {
        PaymentSucceeded event = preparedEvent();
        String body = JSON.writeValueAsString(event);
        MvcResult first = mvc.perform(post("/internal/online-payment-applications").contentType("application/json").content(body))
                .andExpect(status().isOk()).andReturn();
        var firstAck = JSON.readTree(first.getResponse().getContentAsString());
        assertEquals(event.eventId().toString(), firstAck.path("eventId").asString());
        String applicationId = firstAck.path("applicationId").asString();
        assertFalse(applicationId.isBlank());

        MvcResult retry = mvc.perform(post("/internal/online-payment-applications").contentType("application/json").content(body))
                .andExpect(status().isOk()).andReturn();
        assertEquals(applicationId, JSON.readTree(retry.getResponse().getContentAsString()).path("applicationId").asString());
        MvcResult ack = mvc.perform(get("/internal/online-payment-applications/{id}", event.eventId()))
                .andExpect(status().isOk()).andReturn();
        assertEquals(applicationId, JSON.readTree(ack.getResponse().getContentAsString()).path("applicationId").asString());
        mvc.perform(get("/internal/online-payment-applications/{id}", UUID.randomUUID())).andExpect(status().isNotFound());

        assertEquals(0, invoices.findById(invoice, owner).outstandingAmount());
        assertEquals(1, count("SELECT COUNT(*) FROM payment_applications WHERE payment_transaction_id=?", event.paymentTransactionId().toString()));
        assertEquals("APPLIED", reservations.find(event.paymentTransactionId()).orElseThrow().status().name());
        assertNotification("INVOICE_ISSUED");
        assertNotification("PAYMENT_SUCCEEDED");
    }

    @Test
    void issuingAnInvoiceAndEnqueuingNotificationRollBackTogether() {
        UUID draft = UUID.fromString(seedHistoricalDraft(new InvoiceRequest(UUID.fromString(propertyId),
                UUID.randomUUID(), UUID.randomUUID(), tenant, "2026-12",
                List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "Rollback", BigDecimal.ONE, 1000L))), owner).id());
        String eventId = newTransaction().execute(status -> {
            issueHistoricalFixture(draft, owner);
            var pending = notificationBodies(draft, "INVOICE_ISSUED");
            assertEquals(1, pending.size());
            status.setRollbackOnly();
            return JSON.readTree(pending.getFirst()).path("eventId").asText();
        });
        assertEquals("DRAFT", invoices.findById(draft, owner).status().name());
        assertTrue(notificationBodies(draft, "INVOICE_ISSUED").isEmpty());
        issueHistoricalFixture(draft, owner);
        var committed = notificationBodies(draft, "INVOICE_ISSUED");
        assertEquals(1, committed.size());
        assertEquals(eventId, JSON.readTree(committed.getFirst()).path("eventId").asText());
    }

    private List<byte[]> notificationBodies(UUID invoiceId, String type) {
        return jdbc.query("""
                SELECT body FROM billing_notification_outbox
                WHERE JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4), '$.entityId')) = ?
                  AND JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4), '$.eventType')) = ?
                """, (row, index) -> row.getBytes(1), invoiceId.toString(), type);
    }

    private void assertNotification(String type) {
        var bodies = notificationBodies(invoice, type);
        assertEquals(1, bodies.size());
        var event = JSON.readTree(bodies.getFirst());
        assertEquals(1, event.path("schemaVersion").asInt());
        assertNotNull(UUID.fromString(event.path("eventId").asText()));
        assertNotNull(Instant.parse(event.path("occurredAt").asText()));
        assertEquals(tenant.toString(), event.path("recipientUserId").asText());
        assertEquals(invoice.toString(), event.path("entityId").asText());
        assertEquals(2, event.path("payload").size());
        assertFalse(event.path("payload").path("title").asText().isBlank());
        assertFalse(event.path("payload").path("message").asText().isBlank());
    }

    @Test
    void concurrentApplyRetriesReturnOneAckAndOneLedgerEntry() throws Exception {
        PaymentSucceeded event = preparedEvent();
        String body = JSON.writeValueAsString(event);
        var results = race(() -> postApply(body), () -> postApply(body));
        assertEquals(results.getFirst(), results.getLast());
        assertEquals(1, count("SELECT COUNT(*) FROM payment_applications WHERE payment_transaction_id=?", event.paymentTransactionId().toString()));
        assertEquals(1, count("SELECT COUNT(*) FROM billing_online_payment_decisions WHERE payment_transaction_id=? AND application_id IS NOT NULL",
                event.paymentTransactionId().toString()));
        assertEquals(0, invoices.findById(invoice, owner).outstandingAmount());
        assertEquals(200, mvc.perform(get("/internal/online-payment-applications/{id}", event.eventId()))
                .andExpect(status().isOk()).andReturn().getResponse().getStatus());
    }

    @Test
    void zeroFundsConflictAndLateEventAfterReleaseNeverReturnAckOrApplyLedger() throws Exception {
        var prepared = createReservationAndPrepare();
        UUID tx = prepared.request().paymentTransactionId();
        UUID eventId = event();
        var zero = new PaymentSucceeded(eventId, "PaymentSucceeded", 1, tx, invoice, UUID.fromString(propertyId),
                prepared.reservationId(), 0, "VND", "PAYOS", 1000, "0123456789abcdef0123456789abcdef", "case-zero", Instant.now());
        mvc.perform(post("/internal/online-payment-applications").contentType("application/json")
                        .content(JSON.writeValueAsString(zero))).andExpect(status().isConflict());
        assertEquals(0, count("SELECT COUNT(*) FROM payment_applications WHERE payment_transaction_id=?", tx.toString()));
        mvc.perform(get("/internal/online-payment-applications/{id}", eventId)).andExpect(status().isNotFound());

        String closure = """
                {"reservationId":"%s","paymentTransactionId":"%s","status":"FAILED",
                 "amountReceived":0,"evidenceReference":"verified-inquiry:zero-%s"}
                """.formatted(prepared.reservationId(), tx, tx);
        mvc.perform(post("/internal/payment-reservations/{id}/release", tx).contentType("application/json").content(closure))
                .andExpect(status().isOk());
        UUID lateInvoice = createIssuedInvoice(tenant);
        var lateReservation = createReservationAndPrepare(lateInvoice, tenant);
        UUID lateTx = lateReservation.request().paymentTransactionId();
        String lateClosure = """
                {"reservationId":"%s","paymentTransactionId":"%s","status":"FAILED",
                 "amountReceived":0,"evidenceReference":"verified-inquiry:late-%s"}
                """.formatted(lateReservation.reservationId(), lateTx, lateTx);
        mvc.perform(post("/internal/payment-reservations/{id}/release", lateTx).contentType("application/json").content(lateClosure))
                .andExpect(status().isOk());
        PaymentSucceeded late = new PaymentSucceeded(event(), "PaymentSucceeded", 1, lateTx, lateInvoice, UUID.fromString(propertyId),
                lateReservation.reservationId(), 1000, "VND", "PAYOS", 1000, "fedcba9876543210fedcba9876543210", "late-ref", Instant.now());
        mvc.perform(post("/internal/online-payment-applications").contentType("application/json")
                        .content(JSON.writeValueAsString(late))).andExpect(status().isConflict());
        assertEquals(0, count("SELECT COUNT(*) FROM payment_applications WHERE payment_transaction_id=?", lateTx.toString()));
        assertEquals(1, count("SELECT COUNT(*) FROM billing_online_payment_reconciliation WHERE event_id=?", late.eventId().toString()));
        assertEquals(1000, invoices.findById(lateInvoice, owner).outstandingAmount());
    }

    private int postApply(String body) throws Exception {
        return mvc.perform(post("/internal/online-payment-applications").contentType("application/json").content(body))
                .andReturn().getResponse().getStatus();
    }

    private PaymentSucceeded preparedEvent() {
        var reservation = createReservationAndPrepare();
        UUID eventId = event();
        return new PaymentSucceeded(eventId, "PaymentSucceeded", 1, reservation.request().paymentTransactionId(), invoice,
                UUID.fromString(propertyId), reservation.reservationId(), reservation.request().amount(), "VND", "PAYOS",
                1000, "0123456789abcdef0123456789abcdef", "fixture-reference", Instant.now());
    }

    private InvoicePaymentReservationService.Reservation createReservationAndPrepare() {
        return createReservationAndPrepare(invoice, tenant);
    }

    private InvoicePaymentReservationService.Reservation createReservationAndPrepare(UUID invoiceId, UUID tenantUserId) {
        UUID tx = transaction();
        String body = """
                {"invoiceId":"%s","tenantUserId":"%s","amount":1000,"currency":"VND"}
                """.formatted(invoiceId, tenantUserId);
        try {
            MvcResult result = mvc.perform(put("/internal/payment-reservations/{id}", tx)
                            .contentType("application/json").content(body)).andExpect(status().isOk()).andReturn();
            UUID reservationId = UUID.fromString(JSON.readTree(result.getResponse().getContentAsString())
                    .path("reservationId").asString());
            mvc.perform(post("/internal/payment-reservations/{id}/prepare", tx).contentType("application/json")
                            .content("""
                                    {"reservationId":"%s"}
                                    """.formatted(reservationId))).andExpect(status().isOk());
            return reservations.find(tx).orElseThrow();
        } catch (Exception ex) {
            throw new IllegalStateException("Could not establish reservation API fixture", ex);
        }
    }

    private UUID transaction() { UUID id = UUID.randomUUID(); transactionIds.add(id); return id; }
    private UUID event() { UUID id = UUID.randomUUID(); eventIds.add(id); return id; }

    private <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        var barrier = new CyclicBarrier(2);
        var a = workers.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return first.call(); });
        var b = workers.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return second.call(); });
        return List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));
    }
}
