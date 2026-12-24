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
    void upgradesV4ThroughV15AndPreservesBillingEvidence() {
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

        assertEquals(1, Flyway.configure().dataSource(dataSource).target("5").load().migrate().migrationsExecuted);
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

        // Seed decision history and cancellation audit as persisted on V5, before applying V6.
        jdbc.update("""
                INSERT INTO invoice_payment_extensions
                    (id, invoice_id, tenant_user_id, reason, requested_due_date, due_date_before_request, status,
                     created_at, reviewed_at, reviewed_by, review_reason)
                SELECT ?, id, tenant_user_id, 'Historical extension', '2025-12-30', due_date, 'APPROVED',
                    '2025-12-07 08:00:00', '2025-12-08 08:00:00', created_by, 'Agreed'
                FROM invoices WHERE status='PARTIALLY_PAID'
                """, uuid());
        jdbc.update("UPDATE invoices SET due_date='2025-12-30' WHERE status='PARTIALLY_PAID'");
        jdbc.update("""
                UPDATE invoices SET cancelled_at='2025-12-04 08:00:00', cancelled_by=created_by,
                    cancellation_reason='Incorrect draft' WHERE status='CANCELLED'
                """);
        String historicalProjection = """
                SELECT id, property_id, room_id, contract_id, tenant_user_id, billing_period, status, issue_date,
                    due_date, original_due_date, total_amount, paid_amount, created_by, created_at, updated_at,
                    cancelled_by, cancelled_at, cancellation_reason FROM invoices ORDER BY id
                """;
        var v5Invoices = jdbc.queryForList(historicalProjection);
        var v5Extensions = jdbc.queryForList("SELECT * FROM invoice_payment_extensions ORDER BY id");
        assertEquals(1, Flyway.configure().dataSource(dataSource).target("6").load().migrate().migrationsExecuted);
        assertEquals(v5Invoices, jdbc.queryForList(historicalProjection));
        assertEquals(v5Extensions, jdbc.queryForList("SELECT * FROM invoice_payment_extensions ORDER BY id"));
        assertEquals(beforeLines, jdbc.queryForList("SELECT * FROM invoice_lines ORDER BY id"));
        assertEquals(beforeLedger, jdbc.queryForList("SELECT * FROM payment_applications ORDER BY id"));
        jdbc.update("""
                INSERT INTO invoices (id, property_id, room_id, contract_id, tenant_user_id, billing_period,
                    status, total_amount, paid_amount, created_by, replaces_invoice_id)
                SELECT ?, property_id, room_id, contract_id, tenant_user_id, billing_period, 'DRAFT', total_amount,
                    0, created_by, id FROM invoices WHERE status = 'CANCELLED'
                """, uuid());
        var v6Invoices = jdbc.queryForList("SELECT * FROM invoices ORDER BY id");
        var migration = Flyway.configure().dataSource(dataSource).target("7").load();
        assertEquals(1, migration.migrate().migrationsExecuted);
        assertEquals("7", migration.info().current().getVersion().getVersion());
        var reservedInvoice = jdbc.queryForMap("SELECT id, tenant_user_id, created_by FROM invoices WHERE status='PARTIALLY_PAID'");
        String reservation = uuid();
        jdbc.update("""
                INSERT INTO invoice_payment_reservations
                    (id,invoice_id,payment_transaction_id,tenant_user_id,requested_amount,currency,status)
                VALUES (?,?,?,?,60,'VND','CHECKOUT_STARTED')
                """, reservation, reservedInvoice.get("id"), uuid(), reservedInvoice.get("tenant_user_id"));
        jdbc.update("""
                INSERT INTO manual_payment_reconciliation
                    (idempotency_key,invoice_id,reported_by,amount,payment_method,payment_reference,reservation_id,reason)
                VALUES (?,?,?,20,'CASH','historical-evidence',?,'ONLINE_RESERVATION_ACTIVE')
                """, uuid(), reservedInvoice.get("id"), reservedInvoice.get("created_by"), reservation);
        var oldReservations = jdbc.queryForList("SELECT * FROM invoice_payment_reservations ORDER BY id");
        var oldCases = jdbc.queryForList("SELECT * FROM manual_payment_reconciliation ORDER BY idempotency_key");
        var v8 = Flyway.configure().dataSource(dataSource).target("8").load();
        assertEquals(1, v8.migrate().migrationsExecuted);
        String event = uuid();
        String transaction = uuid();
        jdbc.update("INSERT INTO billing_online_payment_events(event_id,payment_transaction_id,fingerprint) VALUES (?,?,UNHEX(SHA2('fixture',256)))", event, transaction);
        jdbc.update("INSERT INTO billing_online_payment_decisions(payment_transaction_id,fingerprint,rejection_reason) VALUES (?,UNHEX(SHA2('fixture',256)),'FIXTURE')", transaction);
        var finalMigration = Flyway.configure().dataSource(dataSource).target("9").load();
        assertEquals(1, finalMigration.migrate().migrationsExecuted);
        assertEquals("9", finalMigration.info().current().getVersion().getVersion());
        assertEquals(transaction, jdbc.queryForObject(
                "SELECT payment_transaction_id FROM billing_online_payment_events WHERE event_id=?", String.class, event));
        assertEquals("FIXTURE", jdbc.queryForObject(
                "SELECT rejection_reason FROM billing_online_payment_decisions WHERE payment_transaction_id=?", String.class, transaction));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM manual_payment_request_keys", Integer.class));
        assertEquals(oldReservations, jdbc.queryForList("SELECT * FROM invoice_payment_reservations ORDER BY id"));
        assertEquals(oldCases, jdbc.queryForList("SELECT * FROM manual_payment_reconciliation ORDER BY idempotency_key"));
        assertEquals(v6Invoices, jdbc.queryForList("SELECT * FROM invoices ORDER BY id"));
        assertEquals(v5Extensions, jdbc.queryForList("SELECT * FROM invoice_payment_extensions ORDER BY id"));
        assertEquals(beforeLines, jdbc.queryForList("SELECT * FROM invoice_lines ORDER BY id"));
        assertEquals(beforeLedger, jdbc.queryForList("SELECT * FROM payment_applications ORDER BY id"));

        jdbc.update("""
                INSERT INTO manual_payment_request_keys(idempotency_key, invoice_id)
                SELECT idempotency_key, invoice_id FROM manual_payment_reconciliation
                """);
        String onlineInvoice = uuid();
        String onlineReservation = uuid();
        String onlineTransaction = uuid();
        String onlineEvent = uuid();
        String onlineApplication = uuid();
        jdbc.update("""
                INSERT INTO invoices (id, property_id, room_id, contract_id, tenant_user_id, billing_period,
                    status, issue_date, due_date, original_due_date, total_amount, paid_amount, created_by)
                SELECT ?, property_id, room_id, ?, tenant_user_id, billing_period,
                    'PAID', issue_date, due_date, original_due_date, 100, 100, created_by
                FROM invoices WHERE id = ?
                """, onlineInvoice, uuid(), reservedInvoice.get("id"));
        jdbc.update("""
                INSERT INTO invoice_payment_reservations
                    (id, invoice_id, payment_transaction_id, tenant_user_id, requested_amount, currency,
                     status, resolved_at, resolution_reason, resolution_evidence_reference)
                VALUES (?, ?, ?, ?, 100, 'VND', 'APPLIED', UTC_TIMESTAMP(6), 'ONLINE_LEDGER_APPLIED', ?)
                """, onlineReservation, onlineInvoice, onlineTransaction, reservedInvoice.get("tenant_user_id"), onlineEvent);
        jdbc.update("""
                INSERT INTO payment_applications
                    (id, invoice_id, source_type, payment_transaction_id, amount, idempotency_key)
                VALUES (?, ?, 'PAYMENT_SERVICE', ?, 100, ?)
                """, onlineApplication, onlineInvoice, onlineTransaction, "online-payment:" + onlineTransaction);
        jdbc.update("""
                INSERT INTO billing_online_payment_events(event_id, payment_transaction_id, fingerprint)
                VALUES (?, ?, UNHEX(SHA2('historical-ack',256)))
                """, onlineEvent, onlineTransaction);
        jdbc.update("""
                INSERT INTO billing_online_payment_decisions(payment_transaction_id, fingerprint, application_id)
                VALUES (?, UNHEX(SHA2('historical-ack',256)), ?)
                """, onlineTransaction, onlineApplication);
        var v9Invoices = jdbc.queryForList("SELECT * FROM invoices ORDER BY id");
        var v9Ledger = jdbc.queryForList("SELECT * FROM payment_applications ORDER BY id");
        var v9Reservations = jdbc.queryForList("SELECT * FROM invoice_payment_reservations ORDER BY id");
        var oldKeys = jdbc.queryForList("SELECT * FROM manual_payment_request_keys ORDER BY idempotency_key");
        var events = jdbc.queryForList("SELECT event_id, payment_transaction_id, HEX(fingerprint) FROM billing_online_payment_events ORDER BY event_id");
        var decisions = jdbc.queryForList("SELECT payment_transaction_id, HEX(fingerprint), application_id, rejection_reason FROM billing_online_payment_decisions ORDER BY payment_transaction_id");
        var v10 = Flyway.configure().dataSource(dataSource).target("10").load();
        assertEquals(1, v10.migrate().migrationsExecuted);
        assertEquals("10", v10.info().current().getVersion().getVersion());
        var upgradedLedger = jdbc.queryForList("SELECT * FROM payment_applications ORDER BY id");
        upgradedLedger.forEach(row -> assertNull(row.remove("partial_approval_id")));
        var upgradedCases = jdbc.queryForList("SELECT * FROM manual_payment_reconciliation ORDER BY idempotency_key");
        upgradedCases.forEach(row -> assertNull(row.remove("requested_approval_id")));
        assertEquals(v9Ledger, upgradedLedger);
        assertEquals(oldCases, upgradedCases);
        assertEquals(oldKeys, jdbc.queryForList("SELECT * FROM manual_payment_request_keys ORDER BY idempotency_key"));
        assertEquals(events, jdbc.queryForList("SELECT event_id, payment_transaction_id, HEX(fingerprint) FROM billing_online_payment_events ORDER BY event_id"));
        assertEquals(decisions, jdbc.queryForList("SELECT payment_transaction_id, HEX(fingerprint), application_id, rejection_reason FROM billing_online_payment_decisions ORDER BY payment_transaction_id"));
        assertEquals(v9Reservations, jdbc.queryForList("SELECT * FROM invoice_payment_reservations ORDER BY id"));
        assertEquals(v9Invoices, jdbc.queryForList("SELECT * FROM invoices ORDER BY id"));
        assertEquals(v5Extensions, jdbc.queryForList("SELECT * FROM invoice_payment_extensions ORDER BY id"));
        assertEquals(beforeLines, jdbc.queryForList("SELECT * FROM invoice_lines ORDER BY id"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM partial_payment_approvals", Integer.class));

        var projections = List.of(
                "SELECT * FROM invoices ORDER BY id",
                "SELECT * FROM invoice_lines ORDER BY id",
                "SELECT * FROM invoice_payment_extensions ORDER BY id",
                "SELECT * FROM payment_applications ORDER BY id",
                "SELECT * FROM invoice_payment_reservations ORDER BY id",
                "SELECT * FROM manual_payment_request_keys ORDER BY idempotency_key",
                "SELECT * FROM manual_payment_reconciliation ORDER BY idempotency_key",
                "SELECT event_id, payment_transaction_id, HEX(fingerprint) FROM billing_online_payment_events ORDER BY event_id",
                "SELECT payment_transaction_id, HEX(fingerprint), application_id, rejection_reason FROM billing_online_payment_decisions ORDER BY payment_transaction_id");
        var v10Rows = projections.stream().map(jdbc::queryForList).toList();
        var v11 = Flyway.configure().dataSource(dataSource).target("11").load();
        assertEquals(1, v11.migrate().migrationsExecuted);
        assertEquals("11", v11.info().current().getVersion().getVersion());
        assertEquals(v10Rows, projections.stream().map(jdbc::queryForList).toList());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM billing_notification_outbox", Integer.class));

        jdbc.update("INSERT INTO billing_notification_outbox (event_id, body) VALUES (?, ?)",
                uuid(), "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var v11Outbox = jdbc.queryForList("""
                SELECT event_id, HEX(body), status, attempts, available_at, lease_token, last_failure, created_at, published_at
                FROM billing_notification_outbox ORDER BY event_id
                """);
        var v12 = Flyway.configure().dataSource(dataSource).target("12").load();
        assertEquals(1, v12.migrate().migrationsExecuted);
        assertEquals("12", v12.info().current().getVersion().getVersion());
        assertEquals(v10Rows, projections.stream().map(jdbc::queryForList).toList());
        assertEquals(v11Outbox, jdbc.queryForList("""
                SELECT event_id, HEX(body), status, attempts, available_at, lease_token, last_failure, created_at, published_at
                FROM billing_notification_outbox ORDER BY event_id
                """));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM invoice_payment_collections", Integer.class));

        String historicalInvoice = jdbc.queryForObject("SELECT id FROM invoices ORDER BY id LIMIT 1", String.class);
        String historicalProperty = jdbc.queryForObject("SELECT property_id FROM invoices WHERE id=?", String.class,
                historicalInvoice);
        jdbc.update("""
                INSERT INTO invoice_payment_collections
                    (id, invoice_id, property_id, staff_user_id, amount, payment_method,
                     payment_reference, idempotency_key)
                VALUES (?, ?, ?, ?, 10, 'CASH', 'historical-v12-receipt', ?)
                """, uuid(), historicalInvoice, historicalProperty, uuid(), uuid());
        var v12Collections = jdbc.queryForList("""
                SELECT id, invoice_id, property_id, staff_user_id, amount, payment_method,
                    requested_approval_id, payment_reference, idempotency_key, recorded_at, status, discrepancy_code
                FROM invoice_payment_collections ORDER BY id
                """);
        var v13 = Flyway.configure().dataSource(dataSource).target("13").load();
        assertEquals(1, v13.migrate().migrationsExecuted);
        assertEquals("13", v13.info().current().getVersion().getVersion());
        assertEquals(v12Collections, jdbc.queryForList("""
                SELECT id, invoice_id, property_id, staff_user_id, amount, payment_method,
                    requested_approval_id, payment_reference, idempotency_key, recorded_at, status, discrepancy_code
                FROM invoice_payment_collections ORDER BY id
                """));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM invoice_payment_collections
                WHERE status='PENDING_OWNER_VERIFICATION' AND verification_idempotency_key IS NULL
                    AND verified_by IS NULL AND verified_at IS NULL AND payment_application_id IS NULL
                    AND verification_discrepancy_code IS NULL
                """, Integer.class));
        var v14 = Flyway.configure().dataSource(dataSource).target("14").load();
        assertEquals(1, v14.migrate().migrationsExecuted);
        assertEquals("14", v14.info().current().getVersion().getVersion());
        assertEquals(v12Collections, jdbc.queryForList("""
                SELECT id, invoice_id, property_id, staff_user_id, amount, payment_method,
                    requested_approval_id, payment_reference, idempotency_key, recorded_at, status, discrepancy_code
                FROM invoice_payment_collections ORDER BY id
                """));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM invoice_payment_cash_handovers", Integer.class));

        var invoicesBeforeRentalPeriods = jdbc.queryForList("SELECT * FROM invoices ORDER BY id");
        // Check the historical V15 transition separately from the later settlement migrations.
        var v15 = Flyway.configure().dataSource(dataSource).target("15").load();
        assertEquals(1, v15.migrate().migrationsExecuted);
        assertEquals("15", v15.info().current().getVersion().getVersion());
        var invoicesAfterRentalPeriods = jdbc.queryForList("SELECT * FROM invoices ORDER BY id");
        invoicesAfterRentalPeriods.forEach(row -> {
            assertNull(row.remove("rental_period_number"));
            assertNull(row.remove("active_rental_period_number"));
        });
        assertEquals(invoicesBeforeRentalPeriods, invoicesAfterRentalPeriods);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM billing_rental_context_snapshots", Integer.class));

        var invoicesAtV15 = jdbc.queryForList("SELECT * FROM invoices ORDER BY id");
        var ledgerAtV15 = jdbc.queryForList("SELECT * FROM payment_applications ORDER BY id");
        String foreignKeys = """
                SELECT CONSTRAINT_NAME FROM information_schema.REFERENTIAL_CONSTRAINTS
                WHERE CONSTRAINT_SCHEMA = DATABASE() ORDER BY CONSTRAINT_NAME
                """;
        var keysAtV15 = jdbc.queryForList(foreignKeys, String.class);

        var latest = Flyway.configure().dataSource(dataSource).load();
        assertEquals(6, latest.migrate().migrationsExecuted);
        assertEquals("21", latest.info().current().getVersion().getVersion());
        assertEquals(java.util.List.of("16", "17", "18", "19", "20", "21"), jdbc.queryForList("""
                SELECT version FROM flyway_schema_history
                WHERE success AND CAST(version AS UNSIGNED) > 15 ORDER BY installed_rank
                """, String.class));
        assertEquals(invoicesAtV15, jdbc.queryForList("SELECT * FROM invoices ORDER BY id"));
        assertEquals(ledgerAtV15, jdbc.queryForList("SELECT * FROM payment_applications ORDER BY id"));
        assertTrue(jdbc.queryForList(foreignKeys, String.class).containsAll(keysAtV15));
        latest.validate();
    }

    @Test
    void v6PreflightRejectsInconsistentCancelledInvoiceBeforeAlteringInvoices() {
        String url = System.getenv("BILLING_IT_INVALID_MIGRATION_DB_URL");
        assumeTrue(url != null, "Requires a separate empty local MySQL schema for invalid V5 fixtures");
        String schema = MySqlIntegrationTestSupport.DatabaseGuard.schema(url);
        var dataSource = new DriverManagerDataSource(url, System.getenv("MYSQL_USER"), System.getenv("MYSQL_PASSWORD"));
        var jdbc = new JdbcTemplate(dataSource);
        assertEquals(schema, jdbc.queryForObject("SELECT DATABASE()", String.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()", Integer.class));
        Flyway.configure().dataSource(dataSource).target("5").load().migrate();
        jdbc.update("""
                INSERT INTO invoices (id, property_id, room_id, contract_id, tenant_user_id, billing_period,
                    status, issue_date, total_amount, paid_amount, created_by)
                VALUES (?, ?, ?, ?, ?, '2025-11', 'CANCELLED', '2025-12-04', 100, 0, ?)
                """, uuid(), uuid(), uuid(), uuid(), uuid(), uuid());
        var error = assertThrows(org.flywaydb.core.api.FlywayException.class,
                () -> Flyway.configure().dataSource(dataSource).load().migrate());
        assertTrue(error.getMessage().contains("v6_cancelled_invoice_was_issued_or_has_payments"), error::getMessage);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM invoices WHERE status='CANCELLED'", Integer.class));
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                    AND table_name='invoices' AND column_name='replaces_invoice_id'
                """, Integer.class));
    }

    private static String uuid() { return UUID.randomUUID().toString(); }
}
