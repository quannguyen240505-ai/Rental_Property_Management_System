package com.rental.payment;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import com.rental.payment.controller.OnlinePaymentController;
import com.rental.payment.integration.BillingInvoiceClient;
import com.rental.payment.integration.PaymentProvider;
import com.rental.payment.integration.BillingReservationClient;
import com.rental.payment.repository.OnlinePaymentRepository;
import com.rental.payment.service.OnlinePaymentService;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OnlinePaymentMySqlIT {
    @Test
    void upgradesV6AndRecoversReservationAndCheckoutAcrossInstances() throws Exception {
        String url = System.getenv("PAYMENT_IT_DB_URL");
        assertNotNull(url);
        assertTrue(url.matches("jdbc:mysql://(localhost|127\\.0\\.0\\.1)(:[0-9]+)?/rental_payment_it_[A-Za-z0-9_]+(\\?.*)?"));
        var source = new DriverManagerDataSource(url, System.getenv("PAYMENT_IT_DB_USER"),
                System.getenv("PAYMENT_IT_DB_PASSWORD"));
        var db = new JdbcTemplate(source);
        assertTrue(db.queryForObject("SELECT DATABASE()", String.class).startsWith("rental_payment_it_"));
        assertNull(Flyway.configure().dataSource(source).load().info().current(), "Use a fresh dedicated schema");
        Flyway.configure().dataSource(source).target("4").cleanDisabled(true).load().migrate();
        UUID receipt = UUID.randomUUID();
        String fixtureId = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO deposit_receipts(id,receipt_code,property_id,room_id,hold_id,customer_id,collected_by,
                    amount,payment_method,status,collected_as)
                VALUES (?,?,?,?,?,?,?,123456,'CASH','REPORTED','STAFF')
                """,receipt.toString(),receipt.toString(),fixtureId,fixtureId,fixtureId,fixtureId,fixtureId);
        db.update("""
                INSERT INTO deposit_receipt_audit_logs(id,receipt_id,changed_by,change_reason,old_values,new_values)
                VALUES (?,?,?,'UPGRADE_FIXTURE',JSON_OBJECT(),JSON_OBJECT('amount',123456))
                """,UUID.randomUUID().toString(),receipt.toString(),fixtureId);
        for(int i=0;i<2;i++){
            db.update("""
                    INSERT INTO payment_transactions(id,invoice_id,tenant_user_id,property_id,amount,idempotency_key)
                    VALUES (?,?,?,?,100,?)
                    """,UUID.randomUUID().toString(),fixtureId,fixtureId,fixtureId,UUID.randomUUID().toString());
        }
        Flyway.configure().dataSource(source).target("5").cleanDisabled(true).load().migrate();
        UUID v5 = UUID.randomUUID();
        db.update("""
                INSERT INTO payment_transactions(id,invoice_id,tenant_user_id,property_id,amount,
                    idempotency_key, status, foundation_managed, checkout_url, provider_transaction_id)
                VALUES (?,?,?,?,100,?,'SUCCESS',TRUE,'https://example.invalid/history','legacy-link')
                """, v5.toString(), UUID.randomUUID().toString(), fixtureId, fixtureId, v5.toString());
        Flyway.configure().dataSource(source).target("6").cleanDisabled(true).load().migrate();
        db.update("""
                INSERT INTO payos_checkout_mapping (order_code, transaction_id, create_attempted,
                    payment_link_id, checkout_url, qr_payload)
                VALUES (123, ?, TRUE, 'legacy-link', 'https://example.invalid/history', 'history-qr')
                """, v5.toString());
        var beforeMapping = db.queryForList("SELECT * FROM payos_checkout_mapping");
        String legacyTopup = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO contract_deposit_topups(id,contract_id,property_id,room_id,customer_id,hold_id,
                    collected_by,amount,payment_method,idempotency_key,status,verified_by,verified_at)
                VALUES (?,?,?,?,?,?,?,5000,'CASH',?,'OWNER_VERIFIED',?,UTC_TIMESTAMP())
                """, legacyTopup, fixtureId, fixtureId, fixtureId, fixtureId, fixtureId, fixtureId,
                UUID.randomUUID().toString(), fixtureId);
        var flyway = Flyway.configure().dataSource(source).cleanDisabled(true).load();
        flyway.migrate();
        assertEquals("10", flyway.info().current().getVersion().getVersion());
        assertEquals(1L, db.queryForObject("""
                SELECT COUNT(*) FROM contract_deposit_topups
                WHERE id=? AND status='OWNER_VERIFIED' AND amount=5000 AND verified_at IS NOT NULL
                    AND customer_confirmed_at IS NULL
                """, Long.class, legacyTopup));
        assertEquals(beforeMapping, db.queryForList("SELECT * FROM payos_checkout_mapping"));
        assertFalse(db.queryForObject("SELECT reservation_managed FROM payment_transactions WHERE id=?",
                Boolean.class, v5.toString()));
        assertEquals("legacy-link", db.queryForObject(
                "SELECT provider_transaction_id FROM payment_transactions WHERE id=? AND status='SUCCESS'", String.class,
                v5.toString()));
        assertEquals("https://example.invalid/history", db.queryForObject(
                "SELECT checkout_url FROM payment_transactions WHERE id=?", String.class, v5.toString()));
        assertEquals(123456L, db.queryForObject("SELECT amount FROM deposit_receipts WHERE id=?", Long.class,receipt.toString()));
        assertEquals(1L, db.queryForObject("SELECT COUNT(*) FROM deposit_receipt_audit_logs WHERE receipt_id=?",Long.class,receipt.toString()));
        assertEquals(2L, db.queryForObject("SELECT COUNT(*) FROM payment_transactions WHERE invoice_id=? AND NOT foundation_managed", Long.class,fixtureId));

        UUID tenant = UUID.randomUUID(), property = UUID.randomUUID(), first = UUID.randomUUID(), second = UUID.randomUUID();
        var actor = OnlinePaymentServiceTest.actor(tenant, "TENANT");
        var billing = mock(BillingInvoiceClient.class);
        when(billing.find(any(), eq(actor))).thenAnswer(call -> new BillingInvoiceClient.Invoice(
                call.getArgument(0), tenant, property, "ISSUED", 100L));
        var fake = new FakeProvider(db);
        var factory = new StaticListableBeanFactory(Map.of("synthetic", fake));
        var repository = new OnlinePaymentRepository(db);
        var bills = new FakeBillingReservations();
        var service = new OnlinePaymentService(billing, repository, factory.getBeanProvider(PaymentProvider.class), Optional.of(bills));
        var restarted = new OnlinePaymentService(billing, new OnlinePaymentRepository(new JdbcTemplate(source)),
                factory.getBeanProvider(PaymentProvider.class), Optional.of(bills));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.start(UUID.fromString(fixtureId), 100, UUID.randomUUID(), actor)).getStatusCode().value());
        var workers = Executors.newFixedThreadPool(2);
        try {
            UUID key = UUID.randomUUID();
            var same = race(workers, () -> service.start(first, 100, key, actor).id().toString(),
                    () -> restarted.start(first, 100, key, actor).id().toString());
            assertEquals(same.getFirst(), same.getLast());
            assertEquals(1, fake.calls.get());
            var different = race(workers, () -> tryStart(service, second, actor),
                    () -> tryStart(service, second, actor));
            assertEquals(1, different.stream().filter("409"::equals).count());
            assertEquals(2, fake.calls.get());
        } finally {
            workers.shutdownNow();
        }
        UUID retryKey = UUID.randomUUID();
        UUID uncertain = UUID.randomUUID();
        bills.loseReserveAck = true;
        assertEquals(503, assertThrows(ResponseStatusException.class,
                () -> service.start(uncertain, 100, retryKey, actor)).getStatusCode().value());
        var durable = repository.findByKey(tenant, retryKey.toString()).orElseThrow();
        var reservationId = bills.rows.get(durable.id()).reservationId();
        assertNull(repository.reservationProgress(durable.id()).reservationId());
        assertEquals(2, fake.calls.get());

        bills.losePrepareAck = true;
        assertEquals(503, assertThrows(ResponseStatusException.class,
                () -> restarted.start(uncertain, 100, retryKey, actor)).getStatusCode().value());
        assertEquals(reservationId, repository.reservationProgress(durable.id()).reservationId());
        assertFalse(repository.reservationProgress(durable.id()).createClaimed());
        assertEquals(2, fake.calls.get());

        fake.timeout = true;
        var pending = restarted.start(uncertain, 100, retryKey, actor);
        assertEquals(durable.id(), pending.id());
        assertEquals(reservationId, repository.reservationProgress(pending.id()).reservationId());
        assertTrue(repository.reservationProgress(pending.id()).createClaimed());
        assertEquals(BillingReservationClient.Status.CHECKOUT_STARTED, bills.rows.get(pending.id()).status());
        assertEquals("PENDING", pending.status());
        assertNull(pending.checkoutUrl());
        assertNull(pending.qrPayload());
        assertFalse(pending.billingApplied());
        assertEquals(pending, service.start(uncertain, 100, retryKey, actor));
        assertEquals(3, fake.calls.get());
        assertThrows(PaymentProvider.InvalidCallback.class, () -> fake.verifyCallback(Map.of(), new byte[0]));
        assertEquals(3L, db.queryForObject("""
                SELECT COUNT(*) FROM payment_transactions WHERE foundation_managed AND status='PENDING'
                AND NOT callback_verified AND verified_at IS NULL AND billing_applied_at IS NULL
                """, Long.class));
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> service.find(pending.id(),
                OnlinePaymentServiceTest.actor(UUID.randomUUID(), "TENANT"))).getStatusCode().value());

        bills.rows.compute(pending.id(), (id, row) -> new BillingReservationClient.Reservation(
                row.reservationId(), row.request(), BillingReservationClient.Status.RELEASED,
                "VERIFIED_ZERO_FUNDS_CANCELLED"));
        var closed = restarted.start(uncertain, 100, retryKey, actor);
        assertEquals("CANCELLED", closed.status());
        assertEquals(3, fake.calls.get());
        assertFalse(repository.hasUnresolved(uncertain));
        fake.timeout = false;
        var controller = new OnlinePaymentController(restarted);
        var reopened = controller.start(UUID.randomUUID(), new OnlinePaymentController.Create(uncertain, 100L), actor).getBody();
        assertNotEquals(pending.id(), reopened.id());
        assertEquals(FakeProvider.QR, reopened.qrPayload());
        assertEquals(FakeProvider.QR, controller.find(reopened.id(), actor).getBody().qrPayload());
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> controller.find(reopened.id(),
                OnlinePaymentServiceTest.actor(UUID.randomUUID(), "TENANT"))).getStatusCode().value());

        var withoutTransport = new OnlinePaymentService(billing, repository, factory.getBeanProvider(PaymentProvider.class),
                Optional.empty());
        assertNull(withoutTransport.find(reopened.id(), actor).qrPayload());

        var active = bills.rows.get(reopened.id());
        bills.rows.put(reopened.id(), new BillingReservationClient.Reservation(active.reservationId(), active.request(),
                BillingReservationClient.Status.RELEASED, null));
        assertNull(controller.find(reopened.id(), actor).getBody().qrPayload());
        bills.rows.put(reopened.id(), active);
        db.update("""
                INSERT INTO payment_reconciliation_cases(id,payment_transaction_id,reason,observation_key)
                VALUES (?,?,'UNDERPAID','fixture')
                """, UUID.randomUUID().toString(), reopened.id().toString());
        assertNull(controller.find(reopened.id(), actor).getBody().qrPayload());
        db.update("DELETE FROM payment_reconciliation_cases WHERE payment_transaction_id=?", reopened.id().toString());
        db.update("UPDATE payment_transactions SET status='SUCCESS' WHERE id=?", reopened.id().toString());
        assertNull(controller.find(reopened.id(), actor).getBody().qrPayload());
    }

    private String tryStart(OnlinePaymentService service, UUID invoice, org.springframework.security.core.Authentication actor) {
        try {
            return service.start(invoice, 100, UUID.randomUUID(), actor).id().toString();
        } catch (ResponseStatusException ex) {
            return Integer.toString(ex.getStatusCode().value());
        }
    }

    private List<String> race(ExecutorService workers, Callable<String> a, Callable<String> b) throws Exception {
        var start = new CyclicBarrier(2);
        var left = workers.submit(() -> { start.await(10, TimeUnit.SECONDS); return a.call(); });
        var right = workers.submit(() -> { start.await(10, TimeUnit.SECONDS); return b.call(); });
        return List.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
    }

    private static final class FakeBillingReservations implements BillingReservationClient {
        private final ConcurrentMap<UUID, Reservation> rows = new ConcurrentHashMap<>();
        private volatile boolean loseReserveAck;
        private volatile boolean losePrepareAck;

        @Override
        public Reservation reserve(Request request) {
            var row = rows.computeIfAbsent(request.paymentTransactionId(),
                    ignored -> new Reservation(UUID.randomUUID(), request, Status.RESERVED, null));
            assertEquals(request, row.request());
            if (loseReserveAck) {
                loseReserveAck = false;
                throw new Unavailable();
            }
            return row;
        }

        @Override
        public Optional<Reservation> find(UUID transactionId) {
            return Optional.ofNullable(rows.get(transactionId));
        }

        @Override
        public Reservation prepareCheckout(UUID transactionId, UUID reservationId) {
            var row = rows.computeIfPresent(transactionId, (ignored, current) -> {
                assertEquals(reservationId, current.reservationId());
                return new Reservation(reservationId, current.request(), Status.CHECKOUT_STARTED, null);
            });
            if (losePrepareAck) {
                losePrepareAck = false;
                throw new Unavailable();
            }
            return row;
        }

        @Override
        public Reservation releaseAfterVerifiedClosure(UUID transactionId, Release release) {
            return rows.computeIfPresent(transactionId, (ignored, current) ->
                    new Reservation(current.reservationId(), current.request(), Status.RELEASED,
                            "VERIFIED_ZERO_FUNDS_" + release.status()));
        }
    }

    // Test classpath only. This adapter cannot authenticate or apply a transaction.
    private static final class FakeProvider implements PaymentProvider {
        private final AtomicInteger calls = new AtomicInteger();
        private volatile boolean timeout;

        static final String QR = "synthetic-verified-provider-payload";
        private final JdbcTemplate db;

        FakeProvider(JdbcTemplate db) { this.db = db; }

        @Override public String name() { return "PAYOS"; }

        @Override public Checkout createCheckout(CheckoutRequest request) {
            calls.incrementAndGet();
            if (timeout) throw new Unavailable();
            String linkId = request.transactionId().toString();
            db.update("""
                    INSERT INTO payos_checkout_mapping(transaction_id, create_attempted, payment_link_id, checkout_url, qr_payload)
                    VALUES (?, TRUE, ?, 'https://example.invalid/checkout', ?)
                    """, request.transactionId().toString(), linkId, QR);
            return new Checkout(URI.create("https://example.invalid/checkout"), linkId);
        }

        @Override public VerifiedResult verifyCallback(Map<String, List<String>> headers, byte[] body) {
            throw new InvalidCallback();
        }

        @Override public VerifiedResult query(UUID transactionId) { throw new Unavailable(); }
    }
}
