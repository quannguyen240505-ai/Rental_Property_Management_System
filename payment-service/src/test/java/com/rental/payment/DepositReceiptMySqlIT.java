package com.rental.payment;

import com.rental.payment.dto.request.CreateDepositReceiptRequest;
import com.rental.payment.entity.DepositPaymentMethod;
import com.rental.payment.integration.DepositHoldVerifier;
import com.rental.payment.integration.VerifiedDepositHold;
import com.rental.payment.repository.DepositReceiptRepository;
import com.rental.payment.repository.CashHandoverRepository;
import com.rental.payment.service.CashHandoverService;
import com.rental.payment.service.DepositReceiptService;
import com.rental.payment.service.SettlementDepositEvidenceService;
import com.rental.payment.service.SettlementDepositEvidenceService.HoldReason;
import org.springframework.transaction.support.TransactionTemplate;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Explicit opt-in: -Dtest=DepositReceiptMySqlIT test. Never points at the app database by default. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DepositReceiptMySqlIT {
    private static DataSource source;
    private AnnotationConfigApplicationContext context;
    private JdbcTemplate jdbc;
    private DepositReceiptService service;
    private DepositHoldVerifier verifier;
    private CashHandoverService handovers;
    private UUID handoverId;
    private UUID hold, user;
    private Authentication staff;

    @BeforeAll void initialize() {
        String url = required("PAYMENT_IT_DB_URL");
        if (!url.matches("jdbc:mysql://(localhost|127\\.0\\.0\\.1)(:[0-9]+)?/rental_payment_it_[A-Za-z0-9_]+(\\?.*)?")) {
            throw new IllegalArgumentException("PAYMENT_IT_DB_URL must point at a local rental_payment_it_* schema");
        }
        source = new DriverManagerDataSource(url, required("PAYMENT_IT_DB_USER"), required("PAYMENT_IT_DB_PASSWORD"));
        jdbc = new JdbcTemplate(source);
        String database = jdbc.queryForObject("SELECT DATABASE()", String.class);
        assertNotNull(database);
        assertTrue(database.startsWith("rental_payment_it_"));
        Flyway.configure().dataSource(source).locations("classpath:db/migration")
                .baselineOnMigrate(false).cleanDisabled(true).load().migrate();
        context = new AnnotationConfigApplicationContext(TxConfig.class);
        service = context.getBean(DepositReceiptService.class);
        verifier = context.getBean(DepositHoldVerifier.class);
        handovers = context.getBean(CashHandoverService.class);
        assertTrue(AopUtils.isAopProxy(service), "Calls must use the real Spring transaction proxy");
    }

    @BeforeEach void setUp() {
        reset(verifier);
        handoverId = null;
        hold = UUID.randomUUID(); user = UUID.randomUUID();
        staff = new UsernamePasswordAuthenticationToken(user.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_STAFF")));
        when(verifier.verifyForCollection(eq(hold), any())).thenReturn(validHold(true, null));
    }

    @Test void customerOwnershipAndConcurrentConfirmation() throws Exception {
        var receipt = service.create(request(500000L), staff);
        var customer = actor(receipt.customerId(), "CUSTOMER");
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> service.confirmCustomer(receipt.id(), actor(UUID.randomUUID(), "CUSTOMER"))).getStatusCode().value());
        assertEquals(1, service.mine(customer).size());
        var statuses = concurrently(() -> service.confirmCustomer(receipt.id(), customer).receipt().status().name(),
                () -> service.confirmCustomer(receipt.id(), customer).receipt().status().name());
        assertEquals(List.of("CUSTOMER_CONFIRMED", "CUSTOMER_CONFIRMED"), statuses);
        var owner = actor(UUID.randomUUID(), "OWNER");
        var entry = assertDoesNotThrow(() -> service.history(receipt.id(), owner)).getFirst();
        assertEquals("CUSTOMER_CONFIRMATION", entry.reason());
        assertEquals(receipt.customerId(), entry.changedBy());
        assertEquals(1, service.history(receipt.id(), owner).size());
    }

    @Test void handoverChecksScopeAndReceivesExactlyOnce() throws Exception {
        var receipt = service.create(request(500000L), staff);
        var owner = actor(UUID.randomUUID(), "OWNER");
        when(verifier.verifyForCollection(eq(hold), eq(staff))).thenThrow(
                new ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN));
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> handovers.create(List.of(receipt.id()), staff)).getStatusCode().value());
        assertEquals(1, handovers.available(owner).stream().filter(item -> item.receiptId().equals(receipt.id())).count());
        doReturn(validHold(false, "HOLD_EXPIRED")).when(verifier).verifyForCollection(eq(hold), eq(staff));
        var outcomes = concurrently(() -> createHandover(receipt.id()), () -> createHandover(receipt.id()));
        assertEquals(1, outcomes.stream().filter("CONFLICT"::equals).count());
        handoverId = UUID.fromString(outcomes.stream().filter(value -> !"CONFLICT".equals(value)).findFirst().orElseThrow());
        var pending = handovers.list(staff).getFirst().handover();
        assertEquals(500000L, pending.totalAmount());
        assertEquals("PENDING", pending.status());
        assertEquals("PENDING", service.byHold(hold, staff).getFirst().cashHandoverStatus());
        assertEquals(receipt.receiptCode(), handovers.list(staff).getFirst().items().getFirst().receiptCode());
        assertNull(pending.ownerId());
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> handovers.reconcile(handoverId, staff)).getStatusCode().value());
        assertEquals(List.of("RECEIVED", "RECEIVED"), concurrently(
                () -> handovers.reconcile(handoverId, owner).handover().status(),
                () -> handovers.reconcile(handoverId, owner).handover().status()));
        var result = handovers.list(staff).getFirst().handover();
        assertEquals(UUID.fromString(owner.getName()), result.ownerId());
        assertNotNull(result.reconciledAt());
        assertEquals(2, service.history(receipt.id(), owner).size());
        assertEquals("REPORTED", service.byHold(hold, owner).getFirst().status().name());
        assertEquals("RECEIVED", service.byHold(hold, staff).getFirst().cashHandoverStatus());
    }

    @Test void ownerCashIsOutsideHandover() {
        var owner = actor(UUID.randomUUID(), "OWNER");
        var receipt = service.create(request(500000L), owner);
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> handovers.create(List.of(receipt.id()), staff)).getStatusCode().value());
        assertTrue(handovers.available(owner).stream().noneMatch(item -> item.receiptId().equals(receipt.id())));
    }

    @Test void staffBankTransferIsOutsideCashWorkflow() {
        var receipt = service.create(new CreateDepositReceiptRequest(
                hold, 500000L, DepositPaymentMethod.BANK_TRANSFER, null), staff);
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> handovers.create(List.of(receipt.id()), staff)).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.confirmCustomer(receipt.id(), actor(receipt.customerId(), "CUSTOMER"))).getStatusCode().value());
    }

    @Test void rollbackRemovesHandoverItemsAndAudit() {
        var receipt = service.create(request(500000L), staff);
        var transaction = new org.springframework.transaction.support.TransactionTemplate(
                context.getBean(PlatformTransactionManager.class));
        var rolledBackId = transaction.execute(tx -> {
            var result = handovers.create(List.of(receipt.id()), staff);
            tx.setRollbackOnly();
            return result.handover().id();
        });
        assertNotNull(rolledBackId);
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM cash_handovers WHERE id = ?",
                Long.class, rolledBackId.toString()));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM cash_handover_items WHERE receipt_id = ?",
                Long.class, receipt.id().toString()));
        assertTrue(service.history(receipt.id(), actor(UUID.randomUUID(), "OWNER")).isEmpty());
        assertTrue(handovers.available(staff).stream().anyMatch(item -> item.receiptId().equals(receipt.id())));
    }

    @Test void personalReadsSurviveRolePromotionAndNeverMutateOrExposeForeignReceipts() {
        var receipt = service.create(request(500000L), staff);
        UUID foreignReceipt = UUID.randomUUID(), foreignCustomer = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO deposit_receipts
                    (id,receipt_code,property_id,room_id,hold_id,customer_id,collected_by,amount,payment_method,status,collected_as)
                SELECT ?,?,property_id,room_id,?,?,collected_by,amount,payment_method,status,collected_as
                FROM deposit_receipts WHERE id=?
                """, foreignReceipt.toString(), "DC-foreign-" + foreignReceipt, UUID.randomUUID().toString(),
                foreignCustomer.toString(), receipt.id().toString());
        try {
            for (var status : com.rental.payment.entity.DepositReceiptStatus.values()) {
                jdbc.update("UPDATE deposit_receipts SET status=? WHERE id=?", status.name(), receipt.id().toString());
                var before = personalReadSnapshot();
                var customerRows = service.mine(actor(receipt.customerId(), "CUSTOMER"));
                var tenantRows = service.mine(actor(receipt.customerId(), "TENANT"));
                assertEquals(customerRows, tenantRows);
                assertEquals(List.of(receipt.id()), tenantRows.stream().map(row -> row.receipt().id()).toList());
                assertEquals(status, tenantRows.getFirst().receipt().status());
                assertEquals(List.of(foreignReceipt), service.mine(actor(foreignCustomer, "TENANT")).stream()
                        .map(row -> row.receipt().id()).toList());
                assertTrue(service.mine(actor(UUID.randomUUID(), "TENANT")).isEmpty());
                assertEquals(403, assertThrows(ResponseStatusException.class,
                        () -> service.confirmCustomer(receipt.id(), actor(receipt.customerId(), "TENANT")))
                        .getStatusCode().value());
                assertEquals(404, assertThrows(ResponseStatusException.class,
                        () -> service.confirmCustomer(receipt.id(), actor(foreignCustomer, "CUSTOMER")))
                        .getStatusCode().value());
                assertEquals(before, personalReadSnapshot(), "Read/denied requests must not change receipt, audit or cash state");
            }
        } finally {
            jdbc.update("DELETE FROM deposit_receipts WHERE id=?", foreignReceipt.toString());
        }
    }

    @Test void holdApprovalReadsVerifiedCashAndReconciledCustodyWithoutSideEffects() {
        var evidence = context.getBean(SettlementDepositEvidenceService.class);
        var owner = actor(UUID.randomUUID(), "OWNER");
        var missing = assertThrows(ResponseStatusException.class, () -> evidence.forHoldApproval(hold));
        assertEquals(404, missing.getStatusCode().value());
        assertEquals("HOLD_DEPOSIT_NOT_FOUND", missing.getReason());
        assertEquals(0L, countReceipts());

        var receipt = service.create(request(1L), staff);
        assertEquals(HoldReason.RECEIPT_NOT_OWNER_VERIFIED, assertApprovalEligibility(evidence, false).reasonCode());
        service.verifyOwner(receipt.id(), owner);
        assertNull(service.byHold(hold, staff).getFirst().customerConfirmedAt());
        assertEquals("NOT_HANDED_OVER", service.byHold(hold, staff).getFirst().cashHandoverStatus());
        assertEquals(HoldReason.CUSTOMER_CONFIRMATION_REQUIRED, assertApprovalEligibility(evidence, false).reasonCode());
        service.confirmCustomer(receipt.id(), actor(receipt.customerId(), "CUSTOMER"));
        assertNotNull(service.byHold(hold, staff).getFirst().customerConfirmedAt());
        assertEquals(service.mine(actor(receipt.customerId(), "CUSTOMER")).getFirst().receipt().customerConfirmedAt(),
                service.byHold(hold, staff).getFirst().customerConfirmedAt());
        assertEquals(HoldReason.CASH_HANDOVER_REQUIRED, assertApprovalEligibility(evidence, false).reasonCode());
        handoverId = handovers.create(List.of(receipt.id()), staff).handover().id();
        assertEquals(HoldReason.CASH_HANDOVER_NOT_RECONCILED, assertApprovalEligibility(evidence, false).reasonCode());
        handovers.reconcile(handoverId, owner);
        var result = assertApprovalEligibility(evidence, true);
        assertEquals(HoldReason.ELIGIBLE, result.reasonCode());
        assertEquals(receipt.id(), result.receiptId());
        assertEquals(receipt.receiptReference(), result.receiptReference());
        assertEquals(receipt.holdId(), result.holdId());
        assertEquals(receipt.propertyId(), result.propertyId());
        assertEquals(receipt.roomId(), result.roomId());
        assertEquals(receipt.customerId(), result.customerId());
        assertEquals(1L, result.amount());

        for (String status : List.of("CANCELLED", "TRANSFERRED")) {
            jdbc.update("UPDATE deposit_receipts SET status = ? WHERE id = ?", status, receipt.id().toString());
            assertEquals(HoldReason.RECEIPT_NOT_USABLE, assertApprovalEligibility(evidence, false).reasonCode());
        }
    }

    @Test void holdApprovalRejectsUnprovenInvalidOrAllocatedReceipts() {
        var evidence = context.getBean(SettlementDepositEvidenceService.class);
        var owner = actor(UUID.randomUUID(), "OWNER");
        var receipt = service.create(new CreateDepositReceiptRequest(
                hold, 1L, DepositPaymentMethod.BANK_TRANSFER, null), owner);
        String id = receipt.id().toString();
        jdbc.update("UPDATE deposit_receipts SET status = 'OWNER_VERIFIED' WHERE id = ?", id);
        assertEquals(HoldReason.RECEIPT_NOT_OWNER_VERIFIED, assertApprovalEligibility(evidence, false).reasonCode());
        jdbc.update("""
                UPDATE deposit_receipts SET owner_verified_by = ?, owner_verified_at = UTC_TIMESTAMP()
                WHERE id = ?
                """, owner.getName(), id);
        assertEquals(HoldReason.ELIGIBLE, assertApprovalEligibility(evidence, true).reasonCode());

        jdbc.update("UPDATE deposit_receipts SET amount = 0 WHERE id = ?", id);
        assertEquals(HoldReason.RECEIPT_NOT_USABLE, assertApprovalEligibility(evidence, false).reasonCode());
        jdbc.update("UPDATE deposit_receipts SET amount = 1, collected_as = NULL WHERE id = ?", id);
        assertEquals(HoldReason.UNKNOWN_COLLECTOR_ROLE, assertApprovalEligibility(evidence, false).reasonCode());
        jdbc.update("UPDATE deposit_receipts SET collected_as = 'OWNER' WHERE id = ?", id);
        jdbc.update("""
                INSERT INTO deposit_allocations (id, receipt_id, contract_id, amount, applied_by)
                VALUES (?, ?, ?, 1, ?)
                """, UUID.randomUUID().toString(), id, UUID.randomUUID().toString(), owner.getName());
        try {
            assertEquals(HoldReason.RECEIPT_NOT_USABLE, assertApprovalEligibility(evidence, false).reasonCode());
        } finally {
            jdbc.update("DELETE FROM deposit_allocations WHERE receipt_id = ?", id);
        }
    }

    @Test void ownerCashNeedsCustomerConfirmationButNoStaffHandover() {
        var evidence = context.getBean(SettlementDepositEvidenceService.class);
        var owner = actor(UUID.randomUUID(), "OWNER");
        var receipt = service.create(request(1L), owner);
        service.verifyOwner(receipt.id(), owner);
        assertEquals(HoldReason.CUSTOMER_CONFIRMATION_REQUIRED, assertApprovalEligibility(evidence, false).reasonCode());
        service.confirmCustomer(receipt.id(), actor(receipt.customerId(), "CUSTOMER"));
        assertEquals(HoldReason.ELIGIBLE, assertApprovalEligibility(evidence, true).reasonCode());
    }

    @Test void holdApprovalSeesCommittedCancellationOnNextEvidenceRead() throws Exception {
        var evidence = context.getBean(SettlementDepositEvidenceService.class);
        var owner = actor(UUID.randomUUID(), "OWNER");
        var receipt = service.create(request(1L), owner);
        service.confirmCustomer(receipt.id(), actor(receipt.customerId(), "CUSTOMER"));
        service.verifyOwner(receipt.id(), owner);

        var transactions = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        var executor = Executors.newSingleThreadExecutor();
        var changed = new CountDownLatch(1);
        var mayCommit = new CountDownLatch(1);
        try {
            var cancel = executor.submit(() -> transactions.executeWithoutResult(status -> {
                jdbc.update("UPDATE deposit_receipts SET status = 'CANCELLED' WHERE id = ?",
                        receipt.id().toString());
                changed.countDown();
                try {
                    if (!mayCommit.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out waiting to commit");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
            }));
            assertTrue(changed.await(10, TimeUnit.SECONDS));
            assertApprovalEligibility(evidence, true);
            mayCommit.countDown();
            cancel.get(10, TimeUnit.SECONDS);
            assertApprovalEligibility(evidence, false);
        } finally {
            mayCommit.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private SettlementDepositEvidenceService.HoldApprovalEvidence assertApprovalEligibility(
            SettlementDepositEvidenceService evidence, boolean eligible) {
        var before = personalReadSnapshot();
        var result = evidence.forHoldApproval(hold);
        assertEquals(eligible, result.eligible());
        assertEquals(before, personalReadSnapshot());
        return result;
    }

    private java.util.Map<String, Object> personalReadSnapshot() {
        var snapshot = new java.util.LinkedHashMap<String, Object>();
        for (String table : List.of("deposit_receipts", "deposit_receipt_audit_logs", "deposit_receipt_hold_locks",
                "cash_handovers", "cash_handover_items", "deposit_allocations")) {
            snapshot.put(table, jdbc.queryForList("SELECT * FROM " + table + " ORDER BY 1"));
        }
        return snapshot;
    }

    private Authentication actor(UUID id, String role) {
        return new UsernamePasswordAuthenticationToken(id.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private String createHandover(UUID receiptId) {
        try {
            return handovers.create(List.of(receiptId), staff).handover().id().toString();
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode().value() != 409) throw ex;
            return "CONFLICT";
        }
    }

    @Test void sameHoldSamePayloadConcurrentReturnsOneReceipt() throws Exception {
        var results = concurrently(() -> service.create(request(500000L), staff).id().toString(),
                () -> service.create(request(500000L), staff).id().toString());
        assertEquals(results.get(0), results.get(1));
        assertEquals(1L, countReceipts());
        assertEquals(500000L, jdbc.queryForObject("SELECT SUM(amount) FROM deposit_receipts WHERE hold_id = ?", Long.class, hold.toString()));
    }

    @Test void sameHoldChangedAmountConcurrentReturnsBusinessConflict() throws Exception {
        var results = concurrently(() -> tryCreate(500000L), () -> tryCreate(600000L));
        assertEquals(1, results.stream().filter("CREATED"::equals).count());
        assertEquals(1, results.stream().filter("CONFLICT"::equals).count());
        assertEquals(1L, countReceipts());
    }

    @Test void expiredHoldRollsBackReceiptAndNewLockRow() {
        var h = validHold(true, null);
        when(verifier.verifyForCollection(eq(hold), any())).thenReturn(new VerifiedDepositHold(
                h.holdId(), h.propertyId(), h.roomId(), h.customerId(), h.holdStatus(), h.roomStatus(),
                OffsetDateTime.now().minusSeconds(1), true, null));
        var ex = assertThrows(ResponseStatusException.class, () -> service.create(request(500000L), staff));
        assertEquals(409, ex.getStatusCode().value());
        assertEquals(0L, countReceipts());
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM deposit_receipt_hold_locks WHERE hold_id = ?", Long.class, hold.toString()));
    }

    @Test void replayAfterReceiptRecordedReturnsOriginalIdAndDoesNotWriteAgain() {
        var first = service.create(request(500000L), staff);
        when(verifier.verifyForCollection(eq(hold), any())).thenReturn(validHold(false, "RECEIPT_ALREADY_EXISTS"));
        var second = service.create(request(500000L), staff);
        assertEquals(first.id(), second.id());
        assertEquals(1L, countReceipts());
    }

    @Test void concurrentOwnerVerificationWritesExactlyOneAudit() throws Exception {
        var receipt = service.create(request(500000L), staff);
        UUID ownerId = UUID.randomUUID();
        var owner = new UsernamePasswordAuthenticationToken(ownerId.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        var results = concurrently(() -> service.verifyOwner(receipt.id(), owner).status().name(),
                () -> service.verifyOwner(receipt.id(), owner).status().name());
        assertEquals(List.of("OWNER_VERIFIED", "OWNER_VERIFIED"), results);
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM deposit_receipt_audit_logs WHERE receipt_id = ?",
                Long.class, receipt.id().toString()));
        var audit = jdbc.queryForMap("""
                SELECT changed_by, change_reason,
                       JSON_UNQUOTE(JSON_EXTRACT(old_values, '$.status')) AS old_status,
                       JSON_UNQUOTE(JSON_EXTRACT(new_values, '$.status')) AS new_status
                FROM deposit_receipt_audit_logs WHERE receipt_id = ?
                """, receipt.id().toString());
        assertEquals(ownerId.toString(), audit.get("changed_by"));
        assertEquals("OWNER_VERIFICATION", audit.get("change_reason"));
        assertEquals("REPORTED", audit.get("old_status"));
        assertEquals("OWNER_VERIFIED", audit.get("new_status"));
        assertEquals(ownerId.toString(), jdbc.queryForObject(
                "SELECT owner_verified_by FROM deposit_receipts WHERE id = ?", String.class, receipt.id().toString()));
    }

    private List<String> concurrently(Callable<String> a, Callable<String> b) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            var first = executor.submit(() -> { start.await(); return a.call(); });
            var second = executor.submit(() -> { start.await(); return b.call(); });
            start.countDown();
            return List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }
    private String tryCreate(long amount) {
        try { service.create(request(amount), staff); return "CREATED"; }
        catch (ResponseStatusException ex) {
            if (ex.getStatusCode().value() != 409) throw ex;
            return "CONFLICT";
        }
    }
    private VerifiedDepositHold validHold(boolean eligible, String reason) {
        // Stable authoritative identifiers across retries; only the eligibility changes.
        return new VerifiedDepositHold(hold,
                UUID.fromString("22222222-2222-4222-8222-222222222222"),
                UUID.fromString("33333333-3333-4333-8333-333333333333"),
                UUID.fromString("44444444-4444-4444-8444-444444444444"),
                "PENDING_VERIFICATION", "RESERVED_PENDING", OffsetDateTime.now().plusHours(1), eligible, reason);
    }
    private CreateDepositReceiptRequest request(long amount) {
        return new CreateDepositReceiptRequest(hold, amount, DepositPaymentMethod.CASH, null);
    }
    private Long countReceipts() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM deposit_receipts WHERE hold_id = ?", Long.class, hold.toString());
    }
    @AfterEach void cleanOwnFixtures() {
        if (handoverId != null) {
            jdbc.update("DELETE FROM cash_handover_items WHERE handover_id = ?", handoverId.toString());
            jdbc.update("DELETE FROM cash_handovers WHERE id = ?", handoverId.toString());
        }
        if (hold != null && jdbc != null) {
            jdbc.update("DELETE FROM deposit_receipt_audit_logs WHERE receipt_id IN (SELECT id FROM deposit_receipts WHERE hold_id = ?)", hold.toString());
            jdbc.update("DELETE FROM deposit_receipts WHERE hold_id = ?", hold.toString());
            jdbc.update("DELETE FROM deposit_receipt_hold_locks WHERE hold_id = ?", hold.toString());
        }
    }
    @AfterAll void close() { if (context != null) context.close(); }
    private String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Set " + name + " for explicit MySQL IT execution");
        return value;
    }
    @Configuration
    @EnableTransactionManagement
    static class TxConfig {
        @Bean DataSource dataSource() { return source; }
        @Bean PlatformTransactionManager transactionManager(DataSource ds) { return new DataSourceTransactionManager(ds); }
        @Bean DepositReceiptRepository repository(DataSource ds) { return new DepositReceiptRepository(new JdbcTemplate(ds)); }
        @Bean SettlementDepositEvidenceService settlementDeposits(DataSource ds) {
            return new SettlementDepositEvidenceService(new JdbcTemplate(ds));
        }
        @Bean DepositHoldVerifier verifier() { return mock(DepositHoldVerifier.class); }
        @Bean CashHandoverRepository handoverRepository(DataSource ds) {
            return new CashHandoverRepository(new JdbcTemplate(ds));
        }
        @Bean CashHandoverService handovers(CashHandoverRepository repository, DepositReceiptRepository receipts,
                                           DepositHoldVerifier verifier) {
            return new CashHandoverService(repository, receipts, verifier);
        }
        @Bean DepositReceiptService service(DepositReceiptRepository repo, DepositHoldVerifier verifier) {
            return new DepositReceiptService(repo, verifier);
        }
    }
}
