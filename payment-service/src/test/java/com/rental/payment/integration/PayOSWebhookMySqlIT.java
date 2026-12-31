package com.rental.payment.integration;

import static com.rental.payment.integration.PaymentEvidenceQueue.Work.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.rental.payment.controller.PayOSWebhookController;
import com.rental.payment.repository.OnlinePaymentRepository;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PayOSWebhookMySqlIT {
    private static final String SECRET = "synthetic-soa13b-checksum";
    private static final JsonMapper JSON = new JsonMapper();
    private static final String PATH = PayOSWebhookController.PATH;
    private final List<UUID> fixtureIds = new ArrayList<>();
    private final ConcurrentLinkedQueue<Reply> replies = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> paths = new ConcurrentLinkedQueue<>();
    private final AtomicInteger unexpectedCalls = new AtomicInteger();
    private final AtomicInteger releaseCalls = new AtomicInteger();
    private volatile BillingReservationClient.Release releasedEvidence;
    private DriverManagerDataSource source;
    private JdbcTemplate db;
    private HttpServer http;
    private PayOSCheckoutStore checkouts;
    private PayOSEvidenceStore evidence;
    private PaymentEvidenceQueue queue;
    private PayOSReconciliationService service;
    private PayOSPaymentProvider provider;
    private MockMvc mvc;

    record Order(UUID id, long code, String link, String reference) {}
    record Reply(byte[] body, long delay) {}

    @BeforeAll
    void upgradeV7() {
        String url = System.getenv("PAYMENT_IT_DB_URL");
        assertNotNull(url);
        assertTrue(url.matches("jdbc:mysql://(localhost|127\\.0\\.0\\.1)(:[0-9]+)?/rental_payment_it_[A-Za-z0-9_]+(\\?.*)?"));
        source = new DriverManagerDataSource(url, System.getenv("PAYMENT_IT_DB_USER"),
                System.getenv("PAYMENT_IT_DB_PASSWORD"));
        db = new JdbcTemplate(source);
        assertNull(Flyway.configure().dataSource(source).load().info().current(), "Use a fresh dedicated schema");
        Flyway.configure().dataSource(source).target("7").cleanDisabled(true).load().migrate();
        UUID id = UUID.randomUUID();
        UUID receipt = UUID.randomUUID();
        String actor = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO deposit_receipts (id,receipt_code,property_id,room_id,hold_id,customer_id,collected_by,
                    amount,payment_method,status,collected_as)
                VALUES (?,?,?,?,?,?,?,1000,'CASH','REPORTED','STAFF')
                """, receipt.toString(), receipt.toString(), actor, actor, actor, actor, actor);
        db.update("""
                INSERT INTO deposit_receipt_audit_logs (id,receipt_id,changed_by,change_reason,old_values,new_values)
                VALUES (?,?,?,'UPGRADE_FIXTURE',JSON_OBJECT(),JSON_OBJECT('amount',1000))
                """, UUID.randomUUID().toString(), receipt.toString(), actor);
        String handover = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO cash_handovers (id,property_id,staff_id,owner_id,total_amount,status)
                VALUES (?,?,?,?,1000,'RECEIVED')
                """, handover, actor, actor, actor);
        db.update("""
                INSERT INTO cash_handover_items (id,handover_id,receipt_id,amount)
                VALUES (?,?,?,1000)
                """, UUID.randomUUID().toString(), handover, receipt.toString());
        new OnlinePaymentRepository(db).insert(id, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 3000,
                "PAYOS", UUID.randomUUID().toString());
        String reservation = UUID.randomUUID().toString();
        db.update("""
                UPDATE payment_transactions SET billing_reservation_id = ?, provider_create_claimed = TRUE,
                    status = 'CANCELLED', checkout_url = 'https://fixture.invalid/checkout' WHERE id = ?
                """, reservation, id.toString());
        db.update("""
                INSERT INTO payos_checkout_mapping (transaction_id,create_attempted,payment_link_id,checkout_url,qr_payload)
                VALUES (?,TRUE,?,'https://fixture.invalid/checkout','fixture-qr')
                """, id.toString(), id.toString());
        List<String> history = List.of("payment_transactions", "payos_checkout_mapping", "deposit_receipts",
                "deposit_receipt_audit_logs", "cash_handovers", "cash_handover_items");
        var before = history.stream().map(table -> db.queryForList("SELECT * FROM " + table)).toList();
        // Isolate the upgrade that introduced webhook evidence and settlement support.
        var upgrade = Flyway.configure().dataSource(source).target("9").cleanDisabled(true).load();
        var result = upgrade.migrate();
        assertEquals(List.of("8", "9"), result.migrations.stream().map(migration -> migration.version).toList());
        assertEquals("9", upgrade.info().current().getVersion().getVersion());
        assertEquals(before, history.stream().map(table -> db.queryForList("SELECT * FROM " + table)).toList());
        assertEquals(0L, db.queryForObject("SELECT COUNT(*) FROM payment_webhook_inbox", Long.class));
        assertEquals(0L, db.queryForObject("SELECT COUNT(*) FROM payment_verification_outbox", Long.class));

        // Exercise the webhook itself against the current schema after checking the upgrade.
        Flyway.configure().dataSource(source).cleanDisabled(true).load().migrate();
        assertEquals(before, history.stream().map(table -> db.queryForList("SELECT * FROM " + table)).toList());
    }

    @BeforeEach
    void setup() throws Exception {
        replies.clear();
        paths.clear();
        unexpectedCalls.set(0);
        releaseCalls.set(0);
        releasedEvidence = null;
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", exchange -> {
            try (exchange) {
                paths.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
                var reply = replies.poll();
                if (reply == null) {
                    unexpectedCalls.incrementAndGet();
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                Thread.sleep(reply.delay());
                exchange.sendResponseHeaders(200, reply.body().length);
                exchange.getResponseBody().write(reply.body());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        http.start();
        restart(Duration.ofSeconds(8));
    }

    private void restart(Duration timeout) {
        var jdbc = new JdbcTemplate(source);
        checkouts = new PayOSCheckoutStore(jdbc);
        evidence = new PayOSEvidenceStore(jdbc);
        queue = new PaymentEvidenceQueue(jdbc, new JdbcTransactionManager(source));
        service = new PayOSReconciliationService(checkouts, evidence, queue, billingReservations());
        provider = new PayOSPaymentProvider(checkouts, HttpClient.newHttpClient(),
                URI.create("http://127.0.0.1:" + http.getAddress().getPort()), "stub-client", "stub-api",
                SECRET, "https://fixture.invalid/return", "https://fixture.invalid/cancel", timeout);
        var beans = new StaticListableBeanFactory(Map.of("payos", provider));
        mvc = MockMvcBuilders.standaloneSetup(new PayOSWebhookController(
                beans.getBeanProvider(PayOSPaymentProvider.class), service)).build();
    }

    private BillingReservationClient billingReservations() {
        return new BillingReservationClient() {
            @Override public Reservation reserve(Request request) { throw new Unavailable(); }
            @Override public Optional<Reservation> find(UUID transactionId) { return Optional.empty(); }
            @Override public Reservation prepareCheckout(UUID transactionId, UUID reservationId) { throw new Unavailable(); }
            @Override public Reservation releaseAfterVerifiedClosure(UUID transactionId, Release release) {
                releaseCalls.incrementAndGet();
                releasedEvidence = release;
                return new Reservation(release.reservationId(), null, Status.RELEASED,
                        "VERIFIED_ZERO_FUNDS_" + release.status().name());
            }
        };
    }

    @AfterEach
    void clean() {
        http.stop(0);
        // This suite requires its own fresh schema. All V8 work rows are fixtures created by this class.
        for (String table : List.of("payment_webhook_inbox", "payment_inquiry_jobs",
                "payment_verification_outbox", "payment_reconciliation_cases")) db.update("DELETE FROM " + table);
        for (UUID id : fixtureIds) {
            db.update("DELETE FROM payos_checkout_mapping WHERE transaction_id = ?", id.toString());
            db.update("DELETE FROM payment_transactions WHERE id = ?", id.toString());
        }
        fixtureIds.clear();
        assertEquals(0, unexpectedCalls.get(), "Every provider call must have an explicit loopback response");
    }

    @Test
    void validatesRequestAndPersistsRegistrationProbeWithoutFinancialEffects() throws Exception {
        long previous = count("payment_transactions");
        Order probe = new Order(null, 123, "124c33293c43417ab7879e14c8d9eb18", "TF230204212323");
        byte[] sample = callback(probe, 3000, "VND", "2023-02-04 18:25:00");
        send(sample, 204);
        send(sample, 204);
        assertEquals(1, count("payment_webhook_inbox"));
        assertEquals(0, db.queryForObject("SELECT COUNT(payment_transaction_id) FROM payment_webhook_inbox", Long.class));
        send(new String(sample, UTF_8).replace("3000", "3001").getBytes(UTF_8), 400);
        send(new String(sample, UTF_8).replace("\"amount\":3000", "\"amount\":3000,\"amount\":3000").getBytes(UTF_8), 400);
        send("{".getBytes(UTF_8), 400);
        send(envelope(Map.of("amount", 3000)), 400);
        send(new byte[PayOSReconciliationService.MAX_WEBHOOK_BYTES + 1], 413);
        send(callback(new Order(null, 987654, probe.link(), "unknown-ref"), 3000, "VND", "2026-12-05 01:00:00"), 422);
        assertEquals(previous, count("payment_transactions"));
        assertEquals(0, count("payment_verification_outbox"));
        var real = order(true);
        db.execute("ALTER TABLE payment_webhook_inbox ADD CONSTRAINT it_reject_transfer CHECK (status <> 'READY')");
        try {
            send(callback(real, 3000), 503);
            assertEquals(1, count("payment_webhook_inbox"));
        } finally {
            db.execute("ALTER TABLE payment_webhook_inbox DROP CHECK it_reject_transfer");
        }
        assertTrue(paths.isEmpty());
    }

    @Test
    void concurrentCallbackIsDedupedAndRestartedWorkersPublishOneDurableEvent() throws Exception {
        var order = order(true);
        var body = callback(order, 3000);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var start = new CyclicBarrier(2);
            var first = workers.submit(() -> { start.await(); send(body, 204); return null; });
            var second = workers.submit(() -> { start.await(); send(body, 204); return null; });
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);
        }
        assertEquals(1, count("payment_webhook_inbox"));
        assertEquals("PENDING", paymentStatus(order));
        assertTrue(paths.isEmpty());
        restart(Duration.ofSeconds(8));
        var crashed = queue.claim(INBOX).orElseThrow();
        expire("payment_webhook_inbox", crashed.id());
        respond(order, "PAID", 3000, order.reference(), 0);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> service.process(provider, INBOX, 1));
            var second = workers.submit(() -> service.process(provider, INBOX, 1));
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);
        }
        assertEquals(1, paths.size());
        assertEquals("SUCCESS", paymentStatus(order));
        assertEquals(1, count("payment_verification_outbox"));
        assertEquals(2, db.queryForObject("SELECT attempt_count FROM payment_webhook_inbox", Integer.class));
        assertEquals("DONE", state("payment_webhook_inbox"));
        assertNull(db.queryForObject("SELECT billing_applied_at FROM payment_transactions WHERE id=?",
                java.sql.Timestamp.class, order.id().toString()));
        assertEquals(order.reference(), JSON.readTree(db.queryForObject("SELECT payload FROM payment_verification_outbox",
                String.class)).get("providerReference").stringValue());

        send(body, 204);
        respond(order, "PENDING", 0, null, 0);
        evidence.enqueue(10);
        db.update("INSERT INTO payment_inquiry_jobs (id) VALUES (?)", order.id().toString());
        service.process(provider, INQUIRY, 1);
        assertEquals("SUCCESS", paymentStatus(order));
        assertEquals(1, count("payment_verification_outbox"));
        db.update("UPDATE payment_inquiry_jobs SET status = 'READY'");
        due("payment_inquiry_jobs");
        respond(order, "PAID", 3000, order.reference(), 0);
        service.process(provider, INQUIRY, 1);
        assertEquals(1, count("payment_verification_outbox"));
        var dispatcher = new PaymentVerificationOutbox(queue, evidence);
        UUID event = UUID.fromString(db.queryForObject("SELECT id FROM payment_verification_outbox", String.class));
        dispatcher.dispatch((id, payload) -> null, 1);
        assertEquals("READY", state("payment_verification_outbox"));
        due("payment_verification_outbox");
        restart(Duration.ofSeconds(8));
        new PaymentVerificationOutbox(queue, evidence).dispatch((id, payload) -> {
            assertEquals(event, id);
            assertEquals(event.toString(), JSON.readTree(payload).get("eventId").stringValue());
            return validAck(id, payload);
        }, 1);
        assertEquals("DONE", state("payment_verification_outbox"));
        assertNotNull(db.queryForObject("SELECT billing_applied_at FROM payment_transactions WHERE id=?",
                java.sql.Timestamp.class, order.id().toString()));
    }

    @Test
    void invalidFullAckCannotCompleteOutboxOrMarkPaymentApplied() throws Exception {
        var order = successfulOrderWithOutbox();
        String payload = db.queryForObject("SELECT payload FROM payment_verification_outbox", String.class);
        UUID eventId = UUID.fromString(db.queryForObject("SELECT id FROM payment_verification_outbox", String.class));
        var valid = validAck(eventId, payload);
        var invalid = new BillingWorkloadTransport.BillingAck(valid.eventId(), valid.paymentTransactionId(),
                valid.applicationId(), UUID.randomUUID(), valid.reservationId(), valid.appliedAmount(),
                valid.currency(), valid.appliedAt());
        new PaymentVerificationOutbox(queue, evidence).dispatch((id, body) -> invalid, 1);
        assertEquals("MANUAL", state("payment_verification_outbox"));
        assertNull(billingAppliedAt(order));
    }

    @Test
    void billingAppliedTimestampAndOutboxCompletionRollbackTogether() throws Exception {
        var order = successfulOrderWithOutbox();
        db.execute("ALTER TABLE payment_transactions ADD CONSTRAINT it_block_billing_ack CHECK (billing_applied_at IS NULL)");
        try {
            String payload = db.queryForObject("SELECT payload FROM payment_verification_outbox", String.class);
            UUID eventId = UUID.fromString(db.queryForObject("SELECT id FROM payment_verification_outbox", String.class));
            new PaymentVerificationOutbox(queue, evidence).dispatch((id, body) -> validAck(id, body), 1);
            assertEquals("READY", state("payment_verification_outbox"));
            assertNull(billingAppliedAt(order));
        } finally {
            db.execute("ALTER TABLE payment_transactions DROP CHECK it_block_billing_ack");
        }
    }

    @Test
    void staleOutboxWorkerCannotCompleteAfterLeaseRecoveryBySecondWorker() throws Exception {
        var order = successfulOrderWithOutbox();
        UUID eventId = UUID.fromString(db.queryForObject("SELECT id FROM payment_verification_outbox", String.class));
        CountDownLatch firstDeliveryEntered = new CountDownLatch(1);
        CountDownLatch secondDeliveryEntered = new CountDownLatch(1);
        CountDownLatch firstCanReturn = new CountDownLatch(1);
        CountDownLatch secondCanReturn = new CountDownLatch(1);
        AtomicInteger deliveryCalls = new AtomicInteger();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        Future<?> first = null;
        Future<?> second = null;
        try {
            first = workers.submit(() -> new PaymentVerificationOutbox(queue, evidence).dispatch((id, body) -> {
                deliveryCalls.incrementAndGet();
                firstDeliveryEntered.countDown();
                await(firstCanReturn);
                return validAck(id, body);
            }, 1));
            awaitDeliveryOrWorkerFailure(firstDeliveryEntered, first);
            expire("payment_verification_outbox", eventId.toString());
            second = workers.submit(() -> new PaymentVerificationOutbox(queue, evidence).dispatch((id, body) -> {
                deliveryCalls.incrementAndGet();
                secondDeliveryEntered.countDown();
                await(secondCanReturn);
                return validAck(id, body);
            }, 1));
            awaitDeliveryOrWorkerFailure(secondDeliveryEntered, second);

            firstCanReturn.countDown();
            first.get(10, TimeUnit.SECONDS);
            assertEquals("PROCESSING", state("payment_verification_outbox"));
            assertNull(billingAppliedAt(order));

            secondCanReturn.countDown();
            second.get(10, TimeUnit.SECONDS);
            assertEquals("DONE", state("payment_verification_outbox"));
            assertNotNull(billingAppliedAt(order));
            assertEquals(2, deliveryCalls.get());
        } finally {
            firstCanReturn.countDown();
            secondCanReturn.countDown();
            workers.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("outbox delivery latch timed out");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("outbox delivery interrupted", ex);
        }
    }

    private static void awaitDeliveryOrWorkerFailure(CountDownLatch entered, Future<?> worker) throws Exception {
        if (!entered.await(5, TimeUnit.SECONDS)) {
            // Surface a worker exception instead of disguising it as a latch timeout.
            worker.get(1, TimeUnit.SECONDS);
            fail("outbox worker completed without entering delivery");
        }
    }

    private Order successfulOrderWithOutbox() throws Exception {
        var order = order(true);
        respond(order, "PAID", 3000, order.reference(), 0);
        db.update("INSERT INTO payment_inquiry_jobs (id) VALUES (?)", order.id().toString());
        service.process(provider, INQUIRY, 1);
        assertEquals("SUCCESS", paymentStatus(order));
        assertEquals(1, count("payment_verification_outbox"));
        due("payment_verification_outbox");
        return order;
    }

    private java.sql.Timestamp billingAppliedAt(Order order) {
        return db.queryForObject("SELECT billing_applied_at FROM payment_transactions WHERE id=?",
                java.sql.Timestamp.class, order.id().toString());
    }

    private BillingWorkloadTransport.BillingAck validAck(UUID eventId, String payload) {
        var event = JSON.readTree(payload);
        return new BillingWorkloadTransport.BillingAck(eventId,
                UUID.fromString(event.get("paymentTransactionId").stringValue()), UUID.randomUUID(),
                UUID.fromString(event.get("invoiceId").stringValue()),
                UUID.fromString(event.get("reservationId").stringValue()), event.get("amount").longValue(),
                event.get("currency").stringValue(), LocalDateTime.now().withNano(0));
    }

    @Test
    void conflictingReferenceOrInquiryReferenceIsQuarantined() throws Exception {
        var order = order(true);
        send(callback(order, 3000), 204);
        send(callback(order, 3100), 204);
        assertEquals(1, count("payment_webhook_inbox"));
        assertEquals(2, cases("REFERENCE_CONFLICT"));
        var duplicateOrder = order(true);
        var sameReference = new Order(duplicateOrder.id(), duplicateOrder.code(), duplicateOrder.link(), order.reference());
        send(callback(sameReference, 3000), 204);
        assertEquals(3, cases("REFERENCE_CONFLICT"));
        assertEquals("MANUAL", state("payment_webhook_inbox"));
        var other = order(true);
        send(callback(other, 3000), 204);
        respond(other, "PAID", 3000, "different-bank-ref", 0);
        service.process(provider, INBOX, 1);
        assertEquals(1, cases("REFERENCE_MISMATCH"));
        assertEquals("PENDING", paymentStatus(other));
        assertEquals(0, count("payment_verification_outbox"));
    }

    @Test
    void signedAnomaliesAndProviderMoneyAreRetainedWithoutDebtApplication() throws Exception {
        checkAnomaly("UNDERPAID", 1500, "UNDERPAID");
        checkAnomaly("PAID", 3100, "OVERPAID");
        checkAnomaly("CANCELLED", 500, "TERMINAL_FUNDS");
        checkAnomaly("PAID", 2000, "INCONSISTENT");
        checkAnomaly("UNRECOGNIZED", 2000, "UNKNOWN");
        var expired = order(true);
        respond(expired, "EXPIRED", 0, null, 0);
        db.update("INSERT INTO payment_inquiry_jobs (id) VALUES (?)", expired.id().toString());
        service.process(provider, INQUIRY, 1);
        assertEquals(1, cases("VERIFIED_ZERO_FUNDS_EXPIRED"));
        assertEquals("CANCELLED", paymentStatus(expired));
        assertEquals(1, releaseCalls.get());
        assertEquals(BillingReservationClient.TerminalStatus.EXPIRED, releasedEvidence.status());
        assertEquals(0, releasedEvidence.amountReceived());
        assertTrue(releasedEvidence.evidenceReference().startsWith("PAYOS:"));
        assertEquals(0, count("payment_verification_outbox"));
    }

    @Test
    void lostWebhookUsesOriginalOrderAndTimeoutBackoffRetainsPendingState() throws Exception {
        var order = order(false);
        evidence.enqueue(10);
        restart(Duration.ofSeconds(1));
        respond(order, "PAID", 3000, order.reference(), 2200);
        service.process(provider, INQUIRY, 1);
        assertEquals("GET /v2/payment-requests/" + order.code(), paths.poll());
        assertEquals("PENDING", paymentStatus(order));
        assertEquals(0, releaseCalls.get(), "Timeout must never be treated as verified zero-funds release evidence");
        assertEquals("READY", state("payment_inquiry_jobs"));
        assertEquals("TIMEOUT", db.queryForObject("SELECT last_error FROM payment_inquiry_jobs", String.class));
        assertTrue(db.queryForObject("SELECT next_retry_at > CURRENT_TIMESTAMP(6) FROM payment_inquiry_jobs", Boolean.class));
        due("payment_inquiry_jobs");
        restart(Duration.ofSeconds(8));
        respond(order, "PAID", 3000, order.reference(), 0);
        service.process(provider, INQUIRY, 1);
        assertEquals("GET /v2/payment-requests/" + order.code(), paths.poll());
        assertEquals("SUCCESS", paymentStatus(order));
        var mapping = checkouts.byTransaction(order.id()).orElseThrow();
        assertEquals(order.code(), mapping.orderCode());
        assertEquals(order.link(), mapping.linkId());
        assertNull(mapping.url());
        assertNull(mapping.qr());
        assertEquals(1, count("payment_verification_outbox"));
    }

    @Test
    void webhookInquiryTimeoutPreservesCommittedInboxAndRetries() throws Exception {
        var order = order(true);
        send(callback(order, 3000), 204);
        restart(Duration.ofSeconds(1));
        respond(order, "PAID", 3000, order.reference(), 2200);
        service.process(provider, INBOX, 1);
        assertEquals("READY", state("payment_webhook_inbox"));
        assertEquals("TIMEOUT", db.queryForObject("SELECT last_error FROM payment_webhook_inbox", String.class));
        assertEquals("PENDING", paymentStatus(order));
        due("payment_webhook_inbox");
        restart(Duration.ofSeconds(8));
        respond(order, "PAID", 3000, order.reference(), 0);
        service.process(provider, INBOX, 1);
        assertEquals("SUCCESS", paymentStatus(order));
        assertEquals(1, count("payment_verification_outbox"));
    }

    @Test
    void failedOutboxInsertRollsBackSuccessAndRetryWritesBoth() throws Exception {
        var order = order(true);
        send(callback(order, 3000), 204);
        db.execute("ALTER TABLE payment_verification_outbox ADD CONSTRAINT it_reject_event CHECK (schema_version <> 1)");
        try {
            respond(order, "PAID", 3000, order.reference(), 0);
            service.process(provider, INBOX, 1);
            assertEquals("PENDING", paymentStatus(order));
            assertEquals(0, count("payment_verification_outbox"));
            assertEquals("READY", state("payment_webhook_inbox"));
        } finally {
            db.execute("ALTER TABLE payment_verification_outbox DROP CHECK it_reject_event");
        }
        due("payment_webhook_inbox");
        respond(order, "PAID", 3000, order.reference(), 0);
        service.process(provider, INBOX, 1);
        assertEquals("SUCCESS", paymentStatus(order));
        assertEquals(1, count("payment_verification_outbox"));
    }

    @Test
    void exhaustedRetriesAndLegacyPaymentsNeedManualReconciliation() throws Exception {
        var original = order(true);
        send(callback(original, 3000), 204);
        db.update("UPDATE payment_webhook_inbox SET attempt_count = ?", PaymentEvidenceQueue.MAX_ATTEMPTS - 1);
        respond(original, "PENDING", 0, null, 0);
        service.process(provider, INBOX, 1);
        assertEquals("MANUAL", state("payment_webhook_inbox"));
        assertEquals("PENDING", paymentStatus(original));
        var legacy = createPayment();
        db.update("UPDATE payment_transactions SET reservation_managed = FALSE WHERE id=?", legacy.toString());
        var beforeReservation = createPayment();
        evidence.enqueue(10);
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM payment_inquiry_jobs WHERE id=?",
                Long.class, beforeReservation.toString()));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM payment_reconciliation_cases WHERE payment_transaction_id=?",
                Long.class, beforeReservation.toString()));
        respond(original, "PENDING", 0, null, 0);
        service.process(provider, INQUIRY, 2);
        assertEquals(1, cases("LEGACY_WITHOUT_PAYOS_MAPPING"));
        assertEquals("PENDING", db.queryForObject("SELECT status FROM payment_transactions WHERE id=?", String.class,
                legacy.toString()));
    }

    private void checkAnomaly(String status, long amount, String reason) throws Exception {
        var order = order(true);
        send(callback(order, amount), 204);
        respond(order, status, amount, order.reference(), 0);
        service.process(provider, INBOX, 1);
        assertEquals("PENDING", paymentStatus(order));
        assertEquals(1, cases(reason));
    }

    private long count(String table) {
        return db.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private long cases(String reason) {
        return db.queryForObject("SELECT COUNT(*) FROM payment_reconciliation_cases WHERE reason=?", Long.class, reason);
    }

    private String state(String table) {
        return db.queryForObject("SELECT status FROM " + table, String.class);
    }

    private String paymentStatus(Order order) {
        return db.queryForObject("SELECT status FROM payment_transactions WHERE id=?", String.class, order.id().toString());
    }

    private UUID createPayment() {
        UUID id = UUID.randomUUID();
        fixtureIds.add(id);
        new OnlinePaymentRepository(db).insert(id, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 3000,
                "PAYOS", UUID.randomUUID().toString());
        return id;
    }

    private Order order(boolean knownLink) {
        UUID id = createPayment();
        checkouts.allocate(id);
        long code = checkouts.byTransaction(id).orElseThrow().orderCode();
        String link = UUID.randomUUID().toString().replace("-", "");
        assertTrue(checkouts.claimCreate(code));
        if (knownLink) assertTrue(checkouts.bindLink(code, link));
        db.update("""
                UPDATE payment_transactions SET billing_reservation_id = ?, provider_create_claimed = TRUE WHERE id = ?
                """, UUID.randomUUID().toString(), id.toString());
        return new Order(id, code, link, "ref-" + code);
    }

    private void expire(String table, String id) {
        db.update("UPDATE " + table + " SET lease_until = TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE id=?", id);
    }

    private void due(String table) {
        db.update("UPDATE " + table + " SET next_retry_at = TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6))");
    }

    private void send(byte[] body, int statusCode) throws Exception {
        mvc.perform(post(PATH).contentType("application/json").content(body)).andExpect(status().is(statusCode));
    }

    private byte[] callback(Order order, long amount) {
        return callback(order, amount, "VND", "2026-12-05 01:00:00");
    }

    private byte[] callback(Order order, long amount, String currency, String time) {
        return envelope(Map.of("orderCode", order.code(), "paymentLinkId", order.link(), "amount", amount,
                "currency", currency, "reference", order.reference(), "transactionDateTime", time,
                "code", "00", "accountNumber", "discarded-fixture-field"));
    }

    private void respond(Order order, String status, long paid, String reference, long delay) {
        List<?> transactions = reference == null ? List.of() :
                List.of(new TreeMap<>(Map.of("reference", reference, "amount", paid)));
        var data = Map.of("id", order.link(), "orderCode", order.code(), "amount", 3000,
                "amountPaid", paid, "amountRemaining", Math.max(0, 3000 - paid),
                "status", status, "transactions", transactions);
        replies.add(new Reply(envelope(data), delay));
    }

    private byte[] envelope(Map<String, ?> data) {
        String canonical = new TreeMap<>(data).entrySet().stream().map(entry -> entry.getKey() + "="
                + (entry.getValue() instanceof List<?> ? JSON.writeValueAsString(entry.getValue()) : entry.getValue()))
                .collect(Collectors.joining("&"));
        String signature = new PayOSSignature(JSON, SECRET).sign(canonical);
        return JSON.writeValueAsBytes(Map.of("code", "00", "success", false, "data", data, "signature", signature));
    }
}
