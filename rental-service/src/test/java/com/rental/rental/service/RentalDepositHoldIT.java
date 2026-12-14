package com.rental.rental.service;
import com.rental.rental.dto.DepositHoldRequest;
import com.rental.rental.dto.DepositHoldRequest.ReceiptAllocation;
import com.rental.rental.dto.FinanceOperationAckResponse;
import com.rental.rental.exception.ContractConflictException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static com.rental.rental.service.RentalFinanceOperationStore.bytes;
@SpringBootTest
@ActiveProfiles("integration")
class RentalDepositHoldIT {
    @Autowired
    private RentalDepositHoldService service;
    @Autowired
    private RentalDepositBalanceService balances;
    @Autowired
    private JdbcTemplate jdbc;
    private UUID contractId;
    private UUID tenantId;
    private UUID checkoutId;
    private UUID settlementId;
    private UUID receiptA;
    private UUID receiptB;
    @BeforeEach
    void setUp() {
        assertEquals("rental_test",
                jdbc.queryForObject("SELECT DATABASE()", String.class));
        tenantId = UUID.randomUUID();
        contractId = UUID.randomUUID();
        checkoutId = UUID.randomUUID();
        settlementId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO tenant_profiles (id, full_name)
                VALUES (?, ?)
                """,
                bytes(tenantId),
                "Finance Hold IT Tenant"
        );
        jdbc.update("""
                INSERT INTO rental_contracts
                (id, room_id, tenant_profile_id, status,
                 start_date, end_date, rent_amount,
                 deposit_required, version)
                VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?, ?, 0)
                """,
                bytes(contractId),
                bytes(UUID.randomUUID()),
                bytes(tenantId),
                Date.valueOf(LocalDate.of(2026, 1, 1)),
                Date.valueOf(LocalDate.of(2027, 1, 1)),
                2000000L,
                1000000L
        );
        jdbc.update("""
                INSERT INTO checkout_settlements
                (id, contract_id, checkout_date,
                 used_room_on_checkout_date)
                VALUES (?, ?, ?, FALSE)
                """,
                bytes(checkoutId),
                bytes(contractId),
                Date.valueOf(LocalDate.of(2026, 6, 1))
        );
        receiptA = createReceipt(600000L);
        receiptB = createReceipt(400000L);
    }
    @AfterEach
    void cleanUp() {
        if (contractId == null) {
            return;
        }
        jdbc.update("""
                DELETE hr FROM rental_deposit_hold_receipts hr
                JOIN rental_deposit_holds h ON h.id = hr.hold_id
                WHERE h.contract_id = ?
                """, bytes(contractId));
        jdbc.update(
                "DELETE FROM rental_finance_operations WHERE contract_id = ?",
                bytes(contractId));
        jdbc.update(
                "DELETE FROM rental_deposit_holds WHERE contract_id = ?",
                bytes(contractId));
        jdbc.update(
                "DELETE FROM rental_deposit_balances WHERE contract_id = ?",
                bytes(contractId));
        jdbc.update(
                "DELETE FROM checkout_settlements WHERE contract_id = ?",
                bytes(contractId));
        jdbc.update(
                "DELETE FROM contract_deposits WHERE contract_id = ?",
                bytes(contractId));
        jdbc.update(
                "DELETE FROM rental_contracts WHERE id = ?",
                bytes(contractId));
        jdbc.update(
                "DELETE FROM tenant_profiles WHERE id = ?",
                bytes(tenantId));
    }
    private UUID createReceipt(long amount) {
        UUID sourceId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO contract_deposits
                (id, contract_id, source_receipt_id, applied_amount)
                VALUES (?, ?, ?, ?)
                """,
                bytes(UUID.randomUUID()),
                bytes(contractId),
                bytes(sourceId),
                amount
        );
        return sourceId;
    }
    private DepositHoldRequest request(
            UUID operationId, long version, long amount) {
        return new DepositHoldRequest(
                operationId,
                checkoutId,
                version,
                amount,
                List.of(new ReceiptAllocation(receiptA, amount))
        );
    }
    private long holdCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM rental_deposit_holds
                WHERE contract_id = ?
                """, Long.class, bytes(contractId));
    }
    private long ackCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM rental_finance_operations
                WHERE contract_id = ?
                """, Long.class, bytes(contractId));
    }
    private void assertUnchanged() {
        assertEquals(0L, holdCount());
        assertEquals(0L, ackCount());
        assertEquals(0L, balances.getBalance(contractId).balanceVersion());
        assertEquals(1000000L,
                balances.getBalance(contractId).availableAmount());
    }
    @Test
    void validHoldPersistsAllocationVersionAndAck() {
        UUID operationId = UUID.randomUUID();
        var ack = service.hold(
                contractId, settlementId,
                request(operationId, 0, 500000L));
        assertEquals("HELD", ack.status());
        assertEquals(operationId, ack.operationId());
        assertEquals(contractId, ack.contractId());
        assertEquals(settlementId, ack.settlementId());
        assertEquals(500000L, ack.amount().longValue());
        assertNotNull(ack.ackId());
        assertNotNull(ack.committedAt());
        var balance = balances.getBalance(contractId);
        assertEquals(1L, balance.balanceVersion());
        assertEquals(500000L, balance.heldAmount());
        assertEquals(500000L, balance.availableAmount());
        assertEquals(0L, balance.consumedAmount());
        assertEquals(0L, balance.refundedAmount());
        assertEquals(1L, holdCount());
        assertEquals(1L, ackCount());
        long allocated = jdbc.queryForObject("""
                SELECT COALESCE(SUM(hr.amount), 0)
                FROM rental_deposit_hold_receipts hr
                JOIN rental_deposit_holds h ON h.id = hr.hold_id
                WHERE h.contract_id = ?
                """, Long.class, bytes(contractId));
        assertEquals(500000L, allocated);
    }
    @Test
    void retryReturnsOriginalAckWithoutChangingBalance() {
        var request = request(UUID.randomUUID(), 0, 500000L);
        var first = service.hold(contractId, settlementId, request);
        var retry = service.hold(contractId, settlementId, request);
        assertEquals(first, retry);
        assertEquals(1L, holdCount());
        assertEquals(1L, ackCount());
        assertEquals(1L, balances.getBalance(contractId).balanceVersion());
    }
    @Test
    void reorderedReceiptsProduceSameCanonicalRequest() {
        UUID operationId = UUID.randomUUID();
        var a = new ReceiptAllocation(receiptA, 600000L);
        var b = new ReceiptAllocation(receiptB, 400000L);
        var first = new DepositHoldRequest(
                operationId, checkoutId, 0,
                1000000L, List.of(a, b));
        var retry = new DepositHoldRequest(
                operationId, checkoutId, 0,
                1000000L, List.of(b, a));
        assertEquals(
                service.hold(contractId, settlementId, first),
                service.hold(contractId, settlementId, retry)
        );
        assertEquals(0L,
                balances.getBalance(contractId).availableAmount());
        assertEquals(1L, ackCount());
    }
    @Test
    void sameOperationWithDifferentAmountIsRejected() {
        UUID operationId = UUID.randomUUID();
        service.hold(contractId, settlementId,
                request(operationId, 0, 300000L));
        assertThrows(ContractConflictException.class, () ->
                service.hold(contractId, settlementId,
                        request(operationId, 0, 400000L)));
        assertEquals(1L, holdCount());
        assertEquals(1L, ackCount());
    }
    @Test
    void sameOperationWithDifferentSettlementIsRejected() {
        var request = request(UUID.randomUUID(), 0, 300000L);
        service.hold(contractId, settlementId, request);
        assertThrows(ContractConflictException.class, () ->
                service.hold(contractId, UUID.randomUUID(), request));
        assertEquals(1L, holdCount());
        assertEquals(1L, ackCount());
    }
    @Test
    void operationTypeMismatchIsRejected() {
        var request = request(UUID.randomUUID(), 0, 300000L);
        service.hold(contractId, settlementId, request);
        jdbc.update("""
                UPDATE rental_finance_operations
                SET operation_type = 'DEPOSIT_APPLY'
                WHERE operation_id = ?
                """, bytes(request.operationId()));
        assertThrows(ContractConflictException.class, () ->
                service.hold(contractId, settlementId, request));
        assertEquals(1L, holdCount());
        assertEquals(1L, ackCount());
    }
    @Test
    void staleVersionIsRejected() {
        assertThrows(ContractConflictException.class, () ->
                service.hold(contractId, settlementId,
                        request(UUID.randomUUID(), 9, 100000L)));
        assertUnchanged();
    }
    @Test
    void insufficientBalanceIsRejected() {
        assertThrows(ContractConflictException.class, () ->
                service.hold(contractId, settlementId,
                        request(UUID.randomUUID(), 0, 1100000L)));
        assertUnchanged();
    }
    @Test
    void insufficientReceiptBalanceIsRejected() {
        assertThrows(ContractConflictException.class, () ->
                service.hold(contractId, settlementId,
                        request(UUID.randomUUID(), 0, 700000L)));
        assertUnchanged();
    }
    @Test
    void duplicateReceiptIsRejected() {
        var request = new DepositHoldRequest(
                UUID.randomUUID(), checkoutId, 0, 200000L,
                List.of(
                        new ReceiptAllocation(receiptA, 100000L),
                        new ReceiptAllocation(receiptA, 100000L)
                ));
        assertThrows(IllegalArgumentException.class, () ->
                service.hold(contractId, settlementId, request));
        assertUnchanged();
    }
    @Test
    void unknownReceiptIsRejected() {
        var request = new DepositHoldRequest(
                UUID.randomUUID(), checkoutId, 0, 100000L,
                List.of(new ReceiptAllocation(
                        UUID.randomUUID(), 100000L)));
        assertThrows(IllegalArgumentException.class, () ->
                service.hold(contractId, settlementId, request));
        assertUnchanged();
    }
    @Test
    void mismatchedAllocationTotalIsRejected() {
        var request = new DepositHoldRequest(
                UUID.randomUUID(), checkoutId, 0, 200000L,
                List.of(new ReceiptAllocation(receiptA, 100000L)));
        assertThrows(IllegalArgumentException.class, () ->
                service.hold(contractId, settlementId, request));
        assertUnchanged();
    }
    @Test
    void wrongCheckoutIsRejected() {
        var request = new DepositHoldRequest(
                UUID.randomUUID(), UUID.randomUUID(), 0, 100000L,
                List.of(new ReceiptAllocation(receiptA, 100000L)));
        assertThrows(ContractConflictException.class, () ->
                service.hold(contractId, settlementId, request));
        assertUnchanged();
    }
    @Test
    void draftContractIsRejected() {
        jdbc.update("""
                UPDATE rental_contracts SET status = 'DRAFT'
                WHERE id = ?
                """, bytes(contractId));
        assertThrows(ContractConflictException.class, () ->
                service.hold(contractId, settlementId,
                        request(UUID.randomUUID(), 0, 100000L)));
        assertUnchanged();
    }
    @Test
    void duplicateSettlementWithNewOperationIsRejected() {
        service.hold(contractId, settlementId,
                request(UUID.randomUUID(), 0, 100000L));
        assertThrows(ContractConflictException.class, () ->
                service.hold(contractId, settlementId,
                        request(UUID.randomUUID(), 1, 100000L)));
        assertEquals(1L, holdCount());
        assertEquals(1L, ackCount());
    }
    @Test
    void concurrentHoldsCannotSpendSameDepositTwice() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var first = executor.submit(() -> {
                start.await();
                return attempt(UUID.randomUUID());
            });
            var second = executor.submit(() -> {
                start.await();
                return attempt(UUID.randomUUID());
            });
            start.countDown();
            int successes =
                    first.get(30, TimeUnit.SECONDS)
                    + second.get(30, TimeUnit.SECONDS);
            assertEquals(1, successes);
            assertEquals(1L, holdCount());
            assertEquals(1L, ackCount());
            assertEquals(1L,
                    balances.getBalance(contractId).balanceVersion());
            assertEquals(400000L,
                    balances.getBalance(contractId).availableAmount());
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(30, TimeUnit.SECONDS);
        }
    }
    private int attempt(UUID settlement) {
        try {
            service.hold(contractId, settlement,
                    request(UUID.randomUUID(), 0, 600000L));
            return 1;
        } catch (ContractConflictException ex) {
            return 0;
        }
    }
    @Test
    void concurrentRetriesReturnIdenticalDurableAck() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        var request = request(UUID.randomUUID(), 0, 500000L);
        try {
            var first = executor.submit(() -> {
                start.await();
                return service.hold(contractId, settlementId, request);
            });
            var second = executor.submit(() -> {
                start.await();
                return service.hold(contractId, settlementId, request);
            });
            start.countDown();
            FinanceOperationAckResponse firstAck =
                    first.get(30, TimeUnit.SECONDS);
            FinanceOperationAckResponse secondAck =
                    second.get(30, TimeUnit.SECONDS);
            assertEquals(firstAck, secondAck);
            assertEquals(1L, holdCount());
            assertEquals(1L, ackCount());
            assertEquals(1L,
                    balances.getBalance(contractId).balanceVersion());
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager
            transactionManager;
    @Test
    void rollbackAfterHoldDoesNotPersistFinanceData() {
        var transaction =
                new org.springframework.transaction.support.TransactionTemplate(
                        transactionManager);
        transaction.setIsolationLevel(
                org.springframework.transaction.TransactionDefinition
                        .ISOLATION_READ_COMMITTED);
        UUID operationId = UUID.randomUUID();
        var request = request(operationId, 0, 500000L);
        assertThrows(IllegalStateException.class, () ->
                transaction.executeWithoutResult(status -> {
                    var ack = service.hold(
                            contractId, settlementId, request);
                    assertEquals("HELD", ack.status());
                    assertEquals(1L, holdCount());
                    assertEquals(1L, ackCount());
                    throw new IllegalStateException(
                            "Simulated failure before commit");
                })
        );
        assertUnchanged();
        Long allocationCount = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM rental_deposit_hold_receipts hr
                JOIN contract_deposits d ON d.id = hr.deposit_id
                WHERE d.contract_id = ?
                """, Long.class, bytes(contractId));
        assertEquals(0L, allocationCount.longValue());
        // The original operation can succeed after rollback.
        var retry = service.hold(
                contractId, settlementId, request);
        assertEquals("HELD", retry.status());
        assertEquals(1L, holdCount());
        assertEquals(1L, ackCount());
        assertEquals(1L,
                balances.getBalance(contractId).balanceVersion());
    }
    @Test
    void receiptBelongingToAnotherContractIsRejected() {
        UUID otherContract = UUID.randomUUID();
        UUID otherReceipt = UUID.randomUUID();
        try {
            jdbc.update("""
                    INSERT INTO rental_contracts
                    (id, room_id, tenant_profile_id,
                     status, start_date, end_date,
                     rent_amount, deposit_required, version)
                    VALUES (?, ?, ?, 'ACTIVE',
                            ?, ?, 2000000, 1000000, 0)
                    """,
                    bytes(otherContract),
                    bytes(UUID.randomUUID()),
                    bytes(tenantId),
                    Date.valueOf(LocalDate.of(2026, 1, 1)),
                    Date.valueOf(LocalDate.of(2027, 1, 1))
            );
            jdbc.update("""
                    INSERT INTO contract_deposits
                    (id, contract_id, source_receipt_id, applied_amount)
                    VALUES (?, ?, ?, 500000)
                    """,
                    bytes(UUID.randomUUID()),
                    bytes(otherContract),
                    bytes(otherReceipt)
            );
            var request = new DepositHoldRequest(
                    UUID.randomUUID(),
                    checkoutId,
                    0,
                    100000L,
                    List.of(
                            new ReceiptAllocation(otherReceipt, 100000L)
                    )
            );
            assertThrows(IllegalArgumentException.class, () ->
                    service.hold(
                            contractId, settlementId, request));
            assertUnchanged();
            assertEquals(500000L,
                    balances.getBalance(otherContract)
                            .availableAmount());
        } finally {
            jdbc.update("""
                    DELETE FROM contract_deposits
                    WHERE contract_id = ?
                    """, bytes(otherContract));
            jdbc.update("""
                    DELETE FROM rental_contracts
                    WHERE id = ?
                    """, bytes(otherContract));
        }
    }
    @Test
    void retryReturnsOriginalAckEvenAfterContractStatusChanges() {
        var request = request(
                UUID.randomUUID(), 0, 500000L);
        var first = service.hold(
                contractId, settlementId, request);
        jdbc.update("""
                UPDATE rental_contracts
                SET status = 'ENDED'
                WHERE id = ?
                """, bytes(contractId));
        var replay = service.hold(
                contractId, settlementId, request);
        assertEquals(first, replay);
        assertEquals(1L, holdCount());
        assertEquals(1L, ackCount());
        assertEquals(1L,
                balances.getBalance(contractId).balanceVersion());
    }

    @Autowired
    private com.rental.rental.repository.RentalContractRepository
            applicationContracts;
    @Autowired
    private com.rental.rental.repository.ContractDepositRepository
            applicationDeposits;
    private void prepareDepositApplication() {
        jdbc.update("""
                UPDATE rental_contracts
                SET status = 'DRAFT',
                    deposit_required = 2000000
                WHERE id = ?
                """, bytes(contractId));
    }
    private org.springframework.transaction.support.TransactionTemplate
            applicationTransaction() {
        var tx = new org.springframework.transaction.support
                .TransactionTemplate(transactionManager);
        tx.setIsolationLevel(
                org.springframework.transaction.TransactionDefinition
                        .ISOLATION_READ_COMMITTED);
        return tx;
    }
    private void applyReceiptInCurrentTransaction(
            UUID sourceReceiptId, long amount) {
        var contract = applicationContracts
                .findByIdForUpdate(contractId)
                .orElseThrow();
        UUID userId = UUID.randomUUID();
        UUID reservationId = UUID.randomUUID();
        contract.getTenantProfile().setUserId(userId);
        applicationContracts.flush();
        PaymentVerificationClient paymentClient =
                receiptId ->
                    new PaymentVerificationClient.VerifiedPayment(
                            receiptId,
                            reservationId,
                            amount,
                            true
                    );
        ReservationVerificationClient reservationClient =
                id ->
                    new ReservationVerificationClient.VerifiedReservation(
                            id,
                            contract.getRoomId(),
                            userId,
                            true
                    );
        var application = new DepositApplicationService(
                applicationDeposits,
                applicationContracts,
                paymentClient,
                reservationClient
        );
        application.applyVerifiedReceipt(
                contractId, sourceReceiptId);
        applicationDeposits.flush();
    }
    @Test
    void depositApplicationIncrementsBalanceVersion() {
        prepareDepositApplication();
        UUID sourceReceiptId = UUID.randomUUID();
        applicationTransaction().executeWithoutResult(status ->
                applyReceiptInCurrentTransaction(
                        sourceReceiptId, 250000L));
        var first = balances.getBalance(contractId);
        assertEquals(1L, first.balanceVersion());
        assertEquals(1250000L, first.totalAppliedAmount());
        assertEquals(1250000L, first.availableAmount());
        assertTrue(
                applicationDeposits.existsBySourceReceiptId(
                        sourceReceiptId));
        assertThrows(ContractConflictException.class, () ->
                applicationTransaction().executeWithoutResult(status ->
                        applyReceiptInCurrentTransaction(
                                sourceReceiptId, 250000L)));
        assertEquals(1L,
                balances.getBalance(contractId).balanceVersion());
        applicationTransaction().executeWithoutResult(status ->
                applyReceiptInCurrentTransaction(
                        UUID.randomUUID(), 100000L));
        var second = balances.getBalance(contractId);
        assertEquals(2L, second.balanceVersion());
        assertEquals(1350000L, second.totalAppliedAmount());
        assertEquals(1350000L, second.availableAmount());
    }
    @Test
    void depositApplicationRollbackRestoresBalanceVersion() {
        prepareDepositApplication();
        UUID sourceReceiptId = UUID.randomUUID();
        assertThrows(IllegalStateException.class, () ->
                applicationTransaction().executeWithoutResult(status -> {
                    applyReceiptInCurrentTransaction(
                            sourceReceiptId, 250000L);
                    var inside = balances.getBalance(contractId);
                    assertEquals(1L, inside.balanceVersion());
                    assertEquals(1250000L, inside.availableAmount());
                    throw new IllegalStateException(
                            "Simulated deposit application failure");
                }));
        assertFalse(
                applicationDeposits.existsBySourceReceiptId(
                        sourceReceiptId));
        var after = balances.getBalance(contractId);
        assertEquals(0L, after.balanceVersion());
        assertEquals(1000000L, after.totalAppliedAmount());
        assertEquals(1000000L, after.availableAmount());
    }
}
