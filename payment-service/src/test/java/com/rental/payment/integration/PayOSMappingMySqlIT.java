package com.rental.payment.integration;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import com.rental.payment.repository.OnlinePaymentRepository;

class PayOSMappingMySqlIT {
    @Test
    void allocatesOncePerUuidAndClaimsOnlyOnePostAcrossConnections() throws Exception {
        String url = System.getenv("PAYMENT_IT_DB_URL");
        assertNotNull(url);
        assertTrue(url.matches("jdbc:mysql://(localhost|127\\.0\\.0\\.1)(:[0-9]+)?/rental_payment_it_[A-Za-z0-9_]+(\\?.*)?"));
        var source = new DriverManagerDataSource(url, System.getenv("PAYMENT_IT_DB_USER"),
                System.getenv("PAYMENT_IT_DB_PASSWORD"));
        var flyway = Flyway.configure().dataSource(source).cleanDisabled(true).load();
        assertNull(flyway.info().current(), "Use a fresh dedicated schema");
        flyway.migrate();
        var db = new JdbcTemplate(source);
        var transactions = new OnlinePaymentRepository(db);
        var first = new PayOSCheckoutStore(db);
        var second = new PayOSCheckoutStore(new JdbcTemplate(source));
        UUID shared = UUID.randomUUID();
        UUID separate = UUID.randomUUID();
        for (UUID id : List.of(shared, separate)) {
            transactions.insert(id, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 3000, "PAYOS", id.toString());
        }
        var barrier = new CyclicBarrier(3);
        try (var workers = Executors.newFixedThreadPool(3)) {
            var winner = workers.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                first.allocate(shared);
                return first.claimCreate(first.byTransaction(shared).orElseThrow().orderCode());
            });
            var duplicate = workers.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                second.allocate(shared);
                return second.claimCreate(second.byTransaction(shared).orElseThrow().orderCode());
            });
            var independent = workers.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                second.allocate(separate);
                return second.byTransaction(separate).orElseThrow().orderCode();
            });
            assertNotEquals(winner.get(15, TimeUnit.SECONDS), duplicate.get(15, TimeUnit.SECONDS));
            long code = first.byTransaction(shared).orElseThrow().orderCode();
            assertNotEquals(code, independent.get(15, TimeUnit.SECONDS));
            assertEquals(2, new HashSet<>(db.queryForList("SELECT order_code FROM payos_checkout_mapping", Long.class)).size());
            var restarted = new PayOSCheckoutStore(new JdbcTemplate(source));
            restarted.allocate(shared);
            assertEquals(code, restarted.byTransaction(shared).orElseThrow().orderCode());
            assertFalse(restarted.claimCreate(code));
            assertTrue(restarted.saveCheckout(code, "link-test", "https://example.invalid/checkout", "qr-test"));
            assertFalse(restarted.saveCheckout(code, "another-link", "https://example.invalid/other", "other"));
            var stored = first.byOrderCode(code).orElseThrow();
            assertEquals(shared, stored.transactionId());
            assertEquals("link-test", stored.linkId());
            assertEquals("qr-test", stored.qr());
            assertEquals("https://example.invalid/checkout", stored.url());
            assertEquals("PENDING", db.queryForObject("SELECT status FROM payment_transactions WHERE id=?",
                    String.class, shared.toString()));
        }
    }
}
