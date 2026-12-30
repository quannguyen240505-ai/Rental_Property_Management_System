package com.rental.billing;

import com.rental.billing.service.InvoiceService;
import com.rental.billing.service.MeterReadingService;
import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        classes = BillingServiceApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
            "spring.datasource.url=${BILLING_IT_DB_URL}",
            "spring.datasource.username=${MYSQL_USER}",
            "spring.datasource.password=${MYSQL_PASSWORD}",
            "auth.service-key=test-only-internal-service-key-1234567890",
            "eureka.client.enabled=false"
        })
@ActiveProfiles("mysql-it")
@ContextConfiguration(initializers = MySqlIntegrationTestSupport.DatabaseGuard.class)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
abstract class MySqlIntegrationTestSupport {

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    protected com.rental.billing.service.InvoiceContractVerifier contractVerifier;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    protected com.rental.billing.service.MeterPropertyVerifier meterPropertyVerifier;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    protected com.rental.billing.config.BillingOwnerLookup ownerLookup;
    protected JdbcTemplate jdbc;
    @Autowired protected DataSource dataSource;
    @Autowired protected PlatformTransactionManager transactionManager;
    @Autowired protected MeterReadingService readings;
    @Autowired protected InvoiceService invoices;

    protected String propertyId;
    protected String roomId;
    protected Authentication owner;
    protected ExecutorService workers;

    @BeforeEach
    void prepareFixture() throws Exception {
        jdbc = new JdbcTemplate(dataSource);
        try (Connection connection = dataSource.getConnection()) {
            assertEquals("MySQL", connection.getMetaData().getDatabaseProductName());
        }
        assertEquals(DatabaseGuard.schema(System.getenv("BILLING_IT_DB_URL")),
                jdbc.queryForObject("SELECT DATABASE()", String.class));

        propertyId = UUID.randomUUID().toString();
        roomId = UUID.randomUUID().toString();
        owner = new UsernamePasswordAuthenticationToken(
                UUID.randomUUID().toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        org.mockito.Mockito.when(ownerLookup.lookup()).thenReturn(
                new com.rental.billing.config.BillingOwnerLookup.Result(
                        com.rental.billing.config.BillingOwnerLookup.Status.FOUND, UUID.fromString(owner.getName())));
        workers = Executors.newFixedThreadPool(2);
    }

    @Autowired private com.rental.billing.repository.InvoiceRepository historicalInvoices;
    @Autowired private com.rental.billing.repository.InvoiceLineRepository historicalLines;
    @Autowired private com.rental.billing.notification.FinanceNotifications historicalNotifications;

    // Seed pre-existing monthly records directly in the isolated test database.
    protected com.rental.billing.dto.InvoiceResponse seedHistoricalDraft(
            com.rental.billing.dto.InvoiceRequest request, Authentication actor) {
        return newTransaction().execute(status -> {
            long total = request.lines().stream().mapToLong(line ->
                    line.quantity().multiply(java.math.BigDecimal.valueOf(line.unitPrice())).longValueExact()).sum();
            var invoice = new com.rental.billing.entity.Invoice(request.propertyId().toString(),
                    request.roomId().toString(), request.contractId().toString(), request.tenantUserId().toString(),
                    request.billingPeriod(), total, actor.getName(),
                    request.replacesInvoiceId() == null ? null : request.replacesInvoiceId().toString());
            historicalInvoices.saveAndFlush(invoice);
            var lines = request.lines().stream().map(line -> new com.rental.billing.entity.InvoiceLine(
                    invoice, line.lineType(), line.description(), line.quantity(), line.unitPrice())).toList();
            historicalLines.saveAllAndFlush(lines);
            return com.rental.billing.dto.InvoiceResponse.fromEntity(invoice, lines);
        });
    }

    protected com.rental.billing.dto.InvoiceResponse issueHistoricalFixture(UUID id, Authentication actor) {
        return newTransaction().execute(status -> {
            var invoice = historicalInvoices.findById(id.toString()).orElseThrow();
            invoice.issue(com.rental.billing.entity.Invoice.businessDate());
            historicalInvoices.flush();
            historicalNotifications.invoiceIssued(invoice);
            return com.rental.billing.dto.InvoiceResponse.fromEntity(invoice,
                    historicalLines.findByInvoice_IdOrderByIdAsc(invoice.getId()));
        });
    }

    protected void seedHistoricalManualPayment(UUID invoiceId, long amount, String method, String reference) {
        String id = invoiceId.toString();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.update("""
                    INSERT INTO payment_applications
                      (id,invoice_id,source_type,manual_reference,manual_method,amount,idempotency_key,applied_by)
                    VALUES (?,?,'MANUAL',?,?,?,?,?)
                    """, UUID.randomUUID().toString(), id, reference, method, amount,
                    UUID.randomUUID().toString(), owner.getName());
            jdbc.update("UPDATE invoices SET paid_amount=paid_amount+?, status='PARTIALLY_PAID' WHERE id=?",
                    amount, id);
        });
    }

    @AfterEach
    void cleanupFixture() throws Exception {
        if (workers != null) {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(15, TimeUnit.SECONDS),
                    "Worker transaction did not terminate; cleanup stopped");
        }
        if (propertyId != null) {
            jdbc.update("""
                    DELETE o FROM billing_notification_outbox o
                    JOIN invoices i ON i.id = JSON_UNQUOTE(JSON_EXTRACT(CONVERT(o.body USING utf8mb4), '$.entityId'))
                    WHERE i.property_id = ?
                    """, propertyId);
            jdbc.update("""
                    DELETE h FROM invoice_payment_cash_handovers h
                    JOIN invoices i ON i.id = h.invoice_id WHERE i.property_id = ?
                    """, propertyId);
            jdbc.update("""
                    DELETE k FROM manual_payment_request_keys k
                    JOIN invoices i ON i.id = k.invoice_id WHERE i.property_id = ?
                    """, propertyId);
            // Delete only this test's UUID fixture, never truncate the database.
            jdbc.update("""
                    DELETE r FROM manual_payment_reconciliation r
                    JOIN invoices i ON i.id = r.invoice_id WHERE i.property_id = ?
                    """, propertyId);
            jdbc.update("""
                    DELETE r FROM invoice_payment_reservations r
                    JOIN invoices i ON i.id = r.invoice_id WHERE i.property_id = ?
                    """, propertyId);
            jdbc.update("""
                    DELETE e FROM invoice_payment_extensions e
                    JOIN invoices i ON i.id = e.invoice_id WHERE i.property_id = ?
                    """, propertyId);
            jdbc.update("""
                    DELETE l FROM invoice_lines l
                    JOIN invoices i ON i.id = l.invoice_id
                    WHERE i.property_id = ?
                    """, propertyId);
            jdbc.update("DELETE FROM payment_applications WHERE invoice_id IN (SELECT id FROM invoices WHERE property_id=?)", propertyId);
            jdbc.update("DELETE FROM partial_payment_approvals WHERE property_id=?", propertyId);
            // Remove replacement leaves first to satisfy the invoice self-reference.
            while (jdbc.update("""
                    DELETE i FROM invoices i
                    LEFT JOIN invoices child ON child.replaces_invoice_id = i.id
                    WHERE i.property_id = ? AND child.id IS NULL
                    """, propertyId) > 0) {
                // Each pass can expose another cancelled predecessor.
            }
            jdbc.update("DELETE FROM utility_readings WHERE property_id = ?", propertyId);
            jdbc.update("DELETE FROM utility_meter_write_locks WHERE room_id = ?", roomId);
        }
    }

    protected TransactionTemplate newTransaction() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(20);
        return transaction;
    }

    protected static void awaitSignal(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for test transaction");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Test transaction interrupted", exception);
        }
    }

    protected void deleteInvoiceNotifications(UUID invoiceId) {
        jdbc.update("""
                DELETE FROM billing_notification_outbox
                WHERE JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4), '$.entityId')) = ?
                """, invoiceId.toString());
    }

    protected long notificationCount(UUID invoiceId, String eventType) {
        return count("""
                SELECT COUNT(*) FROM billing_notification_outbox
                WHERE JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4), '$.entityId')) = ?
                  AND JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4), '$.eventType')) = ?
                """, invoiceId.toString(), eventType);
    }

    protected long count(String sql, Object... parameters) {
        Long value = jdbc.queryForObject(sql, Long.class, parameters);
        return java.util.Objects.requireNonNull(value);
    }

    public static class DatabaseGuard
            implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            String url = context.getEnvironment()
                    .getRequiredProperty("spring.datasource.url");
            schema(url);
        }

        static String schema(String url) {
            if (url == null || !url.matches("^jdbc:mysql://(localhost|127\\.0\\.0\\.1)"
                    + "(:[0-9]+)?/(rental_billing_it_[a-z0-9_]+|soa_qa_[a-f0-9]+_billing_it)(\\?.*)?$")) {
                throw new IllegalStateException(
                        "Integration tests require a LOCAL Billing integration schema"
                        + " supplied through BILLING_IT_DB_URL");
            }
            return java.net.URI.create(url.substring("jdbc:".length())).getPath().substring(1);
        }
    }
}
