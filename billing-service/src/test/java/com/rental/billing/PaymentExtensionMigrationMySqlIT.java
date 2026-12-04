package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class PaymentExtensionMigrationMySqlIT {
    @Test
    void v4ToV5PreservesIssuedDatesBalancesLinesAndLedger() {
        String url = System.getenv("BILLING_IT_MIGRATION_DB_URL");
        assumeTrue(url != null, "Requires a separate empty local MySQL migration schema");
        String schema = MySqlIntegrationTestSupport.DatabaseGuard.schema(url);
        var dataSource = new DriverManagerDataSource(url, System.getenv("MYSQL_USER"), System.getenv("MYSQL_PASSWORD"));
        var jdbc = new JdbcTemplate(dataSource);
        assertEquals(schema, jdbc.queryForObject("SELECT DATABASE()", String.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()", Integer.class));

        Flyway.configure().dataSource(dataSource).target("4").load().migrate();
        List<String> statuses = List.of("ISSUED", "PARTIALLY_PAID", "PAID", "OVERDUE", "DRAFT", "CANCELLED");
        for (String status : statuses) {
            long paid = switch (status) {
                case "PAID" -> 100;
                case "PARTIALLY_PAID", "OVERDUE" -> 40;
                default -> 0;
            };
            String invoiceId = uuid();
            jdbc.update("""
                    INSERT INTO invoices (id, property_id, room_id, contract_id, tenant_user_id, billing_period,
                        status, issue_date, due_date, total_amount, paid_amount, created_by, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, '2025-11', ?, ?, '2025-12-22', 100, ?, ?,
                        '2025-11-30 08:00:00', '2025-12-07 08:00:00')
                    """, invoiceId, uuid(), uuid(), uuid(), uuid(), status,
                    status.equals("DRAFT") || status.equals("CANCELLED") ? null : LocalDate.of(2025, 12, 4),
                    paid, uuid());
            jdbc.update("""
                    INSERT INTO invoice_lines (id, invoice_id, line_type, description, quantity, unit_price, amount)
                    VALUES (?, ?, 'RENT', 'Historical rent', 1, 100, 100)
                    """, uuid(), invoiceId);
            if (paid > 0) {
                jdbc.update("""
                        INSERT INTO payment_applications (id, invoice_id, source_type, manual_method, manual_reference,
                            amount, idempotency_key, applied_by)
                        VALUES (?, ?, 'MANUAL', 'CASH', 'legacy-ref', ?, ?, ?)
                        """, uuid(), invoiceId, paid, uuid(), uuid());
            }
        }
        String invoiceProjection = """
                SELECT id, issue_date, status, total_amount, paid_amount, created_at, updated_at FROM invoices ORDER BY id
                """;
        var beforeInvoices = jdbc.queryForList(invoiceProjection);
        var beforeLines = jdbc.queryForList("SELECT * FROM invoice_lines ORDER BY id");
        var beforeLedger = jdbc.queryForList("SELECT * FROM payment_applications ORDER BY id");

        assertEquals(1, Flyway.configure().dataSource(dataSource).load().migrate().migrationsExecuted);
        assertEquals(beforeInvoices, jdbc.queryForList(invoiceProjection));
        assertEquals(beforeLines, jdbc.queryForList("SELECT * FROM invoice_lines ORDER BY id"));
        assertEquals(beforeLedger, jdbc.queryForList("SELECT * FROM payment_applications ORDER BY id"));
        assertEquals(4, jdbc.queryForObject("""
                SELECT COUNT(*) FROM invoices WHERE issue_date IS NOT NULL
                    AND due_date = '2025-12-22' AND original_due_date = due_date
                """, Integer.class));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM invoices WHERE status = 'DRAFT'
                    AND due_date IS NULL AND original_due_date IS NULL
                """, Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM invoice_payment_extensions", Integer.class));
    }

    private static String uuid() { return UUID.randomUUID().toString(); }
}
