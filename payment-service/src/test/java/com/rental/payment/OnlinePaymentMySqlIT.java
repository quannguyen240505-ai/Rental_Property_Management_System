package com.rental.payment;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import com.rental.payment.integration.BillingInvoiceClient;
import com.rental.payment.integration.PaymentProvider;
import com.rental.payment.repository.OnlinePaymentRepository;
import com.rental.payment.service.OnlinePaymentService;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OnlinePaymentMySqlIT {
    @Test
    void upgradesV4AndSerializesCheckoutWithoutPromotingUnverifiedTransactions() throws Exception {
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
        var flyway = Flyway.configure().dataSource(source).cleanDisabled(true).load();
        flyway.migrate();
        assertEquals("6", flyway.info().current().getVersion().getVersion());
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
        var fake = new FakeProvider();
        var factory = new StaticListableBeanFactory(Map.of("synthetic", fake));
        var repository = new OnlinePaymentRepository(db);
        var service = new OnlinePaymentService(billing, repository, factory.getBeanProvider(PaymentProvider.class));
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.start(UUID.fromString(fixtureId), 100, UUID.randomUUID(), actor)).getStatusCode().value());
        var workers = Executors.newFixedThreadPool(2);
        try {
            UUID key = UUID.randomUUID();
            var same = race(workers, () -> service.start(first, 100, key, actor).id().toString(),
                    () -> service.start(first, 100, key, actor).id().toString());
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
        fake.timeout = true;
        var pending = service.start(uncertain, 100, retryKey, actor);
        assertEquals("PENDING", pending.status());
        assertNull(pending.checkoutUrl());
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

    // Test classpath only. This adapter cannot authenticate or apply a transaction.
    private static final class FakeProvider implements PaymentProvider {
        private final AtomicInteger calls = new AtomicInteger();
        private volatile boolean timeout;

        @Override public String name() { return "TEST"; }

        @Override public Checkout createCheckout(CheckoutRequest request) {
            calls.incrementAndGet();
            if (timeout) throw new Unavailable();
            return new Checkout(URI.create("https://example.invalid/checkout"), request.transactionId().toString());
        }

        @Override public VerifiedResult verifyCallback(Map<String, List<String>> headers, byte[] body) {
            throw new InvalidCallback();
        }

        @Override public VerifiedResult query(UUID transactionId) { throw new Unavailable(); }
    }
}
