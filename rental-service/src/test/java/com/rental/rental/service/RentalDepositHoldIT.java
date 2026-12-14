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
                "DELETE FROM rental_property_activation_intents WHERE contract_id = ?",
                bytes(contractId));
        jdbc.update(
                "DELETE FROM rental_property_release_intents WHERE contract_id = ?",
                bytes(contractId));
        jdbc.update(
                "DELETE FROM rental_finance_completions WHERE contract_id = ?",
                bytes(contractId));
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

    // CHECKPOINT_C_TESTS_BEGIN
    @Autowired
    private RentalDepositSettlementService settlementService;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private RentalFinanceEvidenceClient financeEvidence;
    private void createSettlementHold() {
        service.hold(
                contractId,
                settlementId,
                request(UUID.randomUUID(), 0, 500000L)
        );
    }
    private com.rental.rental.dto.DepositApplyRequest
            applyRequest(UUID operationId, long version) {
        return new com.rental.rental.dto.DepositApplyRequest(
                operationId,
                checkoutId,
                version,
                200000L,
                100000L,
                200000L,
                List.of("ledger-1"),
                List.of("refund-1")
        );
    }
    private com.rental.rental.dto.DepositReleaseRequest
            releaseRequest(UUID operationId, long version) {
        return new com.rental.rental.dto.DepositReleaseRequest(
                operationId, checkoutId, version);
    }
    private RentalFinanceEvidenceClient.VerifiedEvidence evidence(
            String status,
            long debt,
            long deduction,
            long refundDue,
            long refundPaid,
            boolean confirmed,
            boolean fenced,
            boolean noImpact) {
        var billing =
                new com.rental.rental.dto.BillingSettlementVerificationResponse(
                        settlementId,
                        checkoutId,
                        contractId,
                        status,
                        debt,
                        deduction,
                        refundDue,
                        0L,
                        0L,
                        debt + deduction > 0
                                ? List.of("ledger-1") : List.of(),
                        null,
                        "CANCELLED".equals(status),
                        null
                );
        var payment =
                new com.rental.rental.dto.PaymentSettlementVerificationResponse(
                        settlementId,
                        checkoutId,
                        contractId,
                        refundPaid,
                        0L,
                        refundPaid > 0
                                ? "TEST_CONFIRMED"
                                : "TEST_NOT_REQUIRED",
                        "TEST_NOT_REQUIRED",
                        refundPaid > 0
                                ? List.of("refund-1") : List.of(),
                        List.of(),
                        java.time.Instant.now()
                );
        return new RentalFinanceEvidenceClient.VerifiedEvidence(
                billing,
                payment,
                confirmed,
                fenced,
                noImpact
        );
    }
    private void mockValidApply() {
        org.mockito.Mockito.when(
                financeEvidence.verifyForApply(settlementId)
        ).thenReturn(evidence(
                "PROCESSING",
                200000L,
                100000L,
                200000L,
                200000L,
                true,
                false,
                false
        ));
    }
    private void mockValidRelease() {
        org.mockito.Mockito.when(
                financeEvidence.verifyForRelease(settlementId)
        ).thenReturn(evidence(
                "CANCELLED",
                0L,
                0L,
                0L,
                0L,
                false,
                true,
                true
        ));
    }
    private void assertStillHeld() {
        var balance = balances.getBalance(contractId);
        assertEquals(1L, balance.balanceVersion());
        assertEquals(500000L, balance.heldAmount());
        assertEquals(500000L, balance.availableAmount());
        assertEquals(0L, balance.consumedAmount());
        assertEquals(0L, balance.refundedAmount());
        assertEquals(1L, ackCount());
    }
    @Test
    void applyConsumesAndRefundsHeldDeposit() {
        createSettlementHold();
        mockValidApply();
        var ack = settlementService.apply(
                contractId,
                settlementId,
                applyRequest(UUID.randomUUID(), 1L)
        );
        assertEquals("APPLIED", ack.status());
        var balance = balances.getBalance(contractId);
        assertEquals(2L, balance.balanceVersion());
        assertEquals(0L, balance.heldAmount());
        assertEquals(300000L, balance.consumedAmount());
        assertEquals(200000L, balance.refundedAmount());
        assertEquals(500000L, balance.availableAmount());
        assertEquals(2L, ackCount());
    }
    @Test
    void releaseRestoresAvailableDeposit() {
        createSettlementHold();
        mockValidRelease();
        var ack = settlementService.release(
                contractId,
                settlementId,
                releaseRequest(UUID.randomUUID(), 1L)
        );
        assertEquals("RELEASED", ack.status());
        var balance = balances.getBalance(contractId);
        assertEquals(2L, balance.balanceVersion());
        assertEquals(0L, balance.heldAmount());
        assertEquals(1000000L, balance.availableAmount());
        assertEquals(0L, balance.consumedAmount());
        assertEquals(0L, balance.refundedAmount());
        assertEquals(2L, ackCount());
    }
    @Test
    void applyRetryReturnsOriginalAckWithoutCallingUpstream() {
        createSettlementHold();
        mockValidApply();
        var req = applyRequest(UUID.randomUUID(), 1L);
        var first = settlementService.apply(
                contractId, settlementId, req);
        var replay = settlementService.apply(
                contractId, settlementId, req);
        assertEquals(first, replay);
        org.mockito.Mockito.verify(
                financeEvidence,
                org.mockito.Mockito.times(1)
        ).verifyForApply(settlementId);
        assertEquals(2L, ackCount());
        assertEquals(
                2L,
                balances.getBalance(contractId).balanceVersion()
        );
    }
    @Test
    void releaseRetryReturnsOriginalAckWithoutCallingUpstream() {
        createSettlementHold();
        mockValidRelease();
        var req = releaseRequest(UUID.randomUUID(), 1L);
        var first = settlementService.release(
                contractId, settlementId, req);
        var replay = settlementService.release(
                contractId, settlementId, req);
        assertEquals(first, replay);
        org.mockito.Mockito.verify(
                financeEvidence,
                org.mockito.Mockito.times(1)
        ).verifyForRelease(settlementId);
        assertEquals(2L, ackCount());
        assertEquals(
                2L,
                balances.getBalance(contractId).balanceVersion()
        );
    }
    @Test
    void applyRejectsIncorrectFinancialAmount() {
        createSettlementHold();
        org.mockito.Mockito.when(
                financeEvidence.verifyForApply(settlementId)
        ).thenReturn(evidence(
                "PROCESSING",
                100000L,
                100000L,
                100000L,
                100000L,
                true,
                false,
                false
        ));
        assertThrows(
                ContractConflictException.class,
                () -> settlementService.apply(
                        contractId,
                        settlementId,
                        applyRequest(UUID.randomUUID(), 1L)
                )
        );
        assertStillHeld();
    }
    @Test
    void applyRejectsUnconfirmedRefund() {
        createSettlementHold();
        org.mockito.Mockito.when(
                financeEvidence.verifyForApply(settlementId)
        ).thenReturn(evidence(
                "PROCESSING",
                200000L,
                100000L,
                200000L,
                200000L,
                false,
                false,
                false
        ));
        assertThrows(
                ContractConflictException.class,
                () -> settlementService.apply(
                        contractId,
                        settlementId,
                        applyRequest(UUID.randomUUID(), 1L)
                )
        );
        assertStillHeld();
    }
    @Test
    void releaseRejectsCancellationWithoutFence() {
        createSettlementHold();
        org.mockito.Mockito.when(
                financeEvidence.verifyForRelease(settlementId)
        ).thenReturn(evidence(
                "CANCELLED",
                0L, 0L, 0L, 0L,
                false, false, true
        ));
        assertThrows(
                ContractConflictException.class,
                () -> settlementService.release(
                        contractId,
                        settlementId,
                        releaseRequest(UUID.randomUUID(), 1L)
                )
        );
        assertStillHeld();
    }
    @Test
    void releaseRejectsPendingFinancialOperations() {
        createSettlementHold();
        org.mockito.Mockito.when(
                financeEvidence.verifyForRelease(settlementId)
        ).thenReturn(evidence(
                "CANCELLED",
                0L, 0L, 0L, 0L,
                false, true, false
        ));
        assertThrows(
                ContractConflictException.class,
                () -> settlementService.release(
                        contractId,
                        settlementId,
                        releaseRequest(UUID.randomUUID(), 1L)
                )
        );
        assertStillHeld();
    }
    @Test
    void releaseRejectsExistingFinancialImpact() {
        createSettlementHold();
        org.mockito.Mockito.when(
                financeEvidence.verifyForRelease(settlementId)
        ).thenReturn(evidence(
                "CANCELLED",
                100000L, 0L, 0L, 0L,
                false, true, true
        ));
        assertThrows(
                ContractConflictException.class,
                () -> settlementService.release(
                        contractId,
                        settlementId,
                        releaseRequest(UUID.randomUUID(), 1L)
                )
        );
        assertStillHeld();
    }
    @Test
    void applyRejectsStaleBalanceVersion() {
        createSettlementHold();
        assertThrows(
                ContractConflictException.class,
                () -> settlementService.apply(
                        contractId,
                        settlementId,
                        applyRequest(UUID.randomUUID(), 0L)
                )
        );
        org.mockito.Mockito.verifyNoInteractions(
                financeEvidence
        );
        assertStillHeld();
    }
    @Test
    void applyRejectsUnavailableEvidence() {
        createSettlementHold();
        org.mockito.Mockito.when(
                financeEvidence.verifyForApply(settlementId)
        ).thenReturn(null);
        assertThrows(
                com.rental.rental.exception.FinanceEvidenceUnavailableException.class,
                () -> settlementService.apply(
                        contractId,
                        settlementId,
                        applyRequest(UUID.randomUUID(), 1L)
                )
        );
        assertStillHeld();
    }
    @Test
    void appliedHoldCannotBeReleased() {
        createSettlementHold();
        mockValidApply();
        settlementService.apply(
                contractId,
                settlementId,
                applyRequest(UUID.randomUUID(), 1L)
        );
        assertThrows(
                ContractConflictException.class,
                () -> settlementService.release(
                        contractId,
                        settlementId,
                        releaseRequest(UUID.randomUUID(), 2L)
                )
        );
        assertEquals(2L, ackCount());
        assertEquals(
                2L,
                balances.getBalance(contractId).balanceVersion()
        );
    }
    @Test
    void releasedHoldCannotBeApplied() {
        createSettlementHold();
        mockValidRelease();
        settlementService.release(
                contractId,
                settlementId,
                releaseRequest(UUID.randomUUID(), 1L)
        );
        assertThrows(
                ContractConflictException.class,
                () -> settlementService.apply(
                        contractId,
                        settlementId,
                        applyRequest(UUID.randomUUID(), 2L)
                )
        );
        assertEquals(2L, ackCount());
        assertEquals(
                1000000L,
                balances.getBalance(contractId).availableAmount()
        );
    }
    @Test
    void applyRollbackRestoresHeldDeposit() {
        createSettlementHold();
        mockValidApply();
        assertThrows(
                IllegalStateException.class,
                () -> applicationTransaction()
                        .executeWithoutResult(status -> {
                            settlementService.apply(
                                    contractId,
                                    settlementId,
                                    applyRequest(
                                            UUID.randomUUID(), 1L)
                            );
                            throw new IllegalStateException(
                                    "Simulated failure before commit");
                        })
        );
        assertStillHeld();
    }
    @Test
    void releaseRollbackRestoresHeldDeposit() {
        createSettlementHold();
        mockValidRelease();
        assertThrows(
                IllegalStateException.class,
                () -> applicationTransaction()
                        .executeWithoutResult(status -> {
                            settlementService.release(
                                    contractId,
                                    settlementId,
                                    releaseRequest(
                                            UUID.randomUUID(), 1L)
                            );
                            throw new IllegalStateException(
                                    "Simulated failure before commit");
                        })
        );
        assertStillHeld();
    }
    @Test
    void concurrentApplyAndReleaseAllowOnlyOneTransition()
            throws Exception {
        createSettlementHold();
        mockValidApply();
        mockValidRelease();
        var executor =
                java.util.concurrent.Executors
                        .newFixedThreadPool(2);
        var start =
                new java.util.concurrent.CountDownLatch(1);
        try {
            var apply = executor.submit(() -> {
                start.await();
                try {
                    settlementService.apply(
                            contractId,
                            settlementId,
                            applyRequest(UUID.randomUUID(), 1L)
                    );
                    return 1;
                } catch (ContractConflictException ex) {
                    return 0;
                }
            });
            var release = executor.submit(() -> {
                start.await();
                try {
                    settlementService.release(
                            contractId,
                            settlementId,
                            releaseRequest(UUID.randomUUID(), 1L)
                    );
                    return 1;
                } catch (ContractConflictException ex) {
                    return 0;
                }
            });
            start.countDown();
            int successes =
                    apply.get(
                            30,
                            java.util.concurrent.TimeUnit.SECONDS)
                    + release.get(
                            30,
                            java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(1, successes);
            assertEquals(2L, ackCount());
            var balance = balances.getBalance(contractId);
            assertEquals(2L, balance.balanceVersion());
            assertEquals(0L, balance.heldAmount());
            assertEquals(
                    balance.totalAppliedAmount(),
                    balance.availableAmount()
                            + balance.consumedAmount()
                            + balance.refundedAmount()
            );
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(
                    30,
                    java.util.concurrent.TimeUnit.SECONDS
            );
        }
    }
    // CHECKPOINT_C_TESTS_END

    // CHECKPOINT_D_TESTS_BEGIN
    @Autowired
    private RentalFinanceCompletionService completionService;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private RentalFinanceCompletionEvidenceClient completionEvidence;
    private UUID fullyApplyDepositForCompletion() {
        service.hold(
                contractId,
                settlementId,
                new DepositHoldRequest(
                        UUID.randomUUID(),
                        checkoutId,
                        0L,
                        1000000L,
                        List.of(
                                new ReceiptAllocation(receiptA, 600000L),
                                new ReceiptAllocation(receiptB, 400000L)
                        )
                )
        );
        org.mockito.Mockito.when(
                financeEvidence.verifyForApply(settlementId)
        ).thenReturn(evidence(
                "PROCESSING",
                400000L,
                100000L,
                500000L,
                500000L,
                true,
                false,
                false
        ));
        var applied = settlementService.apply(
                contractId,
                settlementId,
                new com.rental.rental.dto.DepositApplyRequest(
                        UUID.randomUUID(),
                        checkoutId,
                        1L,
                        400000L,
                        100000L,
                        500000L,
                        List.of("ledger-1"),
                        List.of("refund-1")
                )
        );
        return applied.ackId();
    }
    private com.rental.rental.dto.FinanceCompletionRequest
            completionRequest(UUID operationId) {
        return new com.rental.rental.dto.FinanceCompletionRequest(
                operationId, checkoutId);
    }
    private void mockCompletion(
            String billingStatus,
            UUID applyAck,
            long outstanding,
            long refundDue,
            long refundPaid,
            long additionalDue,
            long additionalPaid,
            boolean finalEvidence,
            boolean zeroDeposit,
            UUID evidenceContract) {
        long debt = zeroDeposit ? 0L : 400000L;
        long deduction = zeroDeposit ? 0L : 100000L;
        var billing =
                new com.rental.rental.dto.BillingSettlementVerificationResponse(
                        settlementId,
                        checkoutId,
                        evidenceContract,
                        billingStatus,
                        debt,
                        deduction,
                        refundDue,
                        additionalDue,
                        outstanding,
                        zeroDeposit
                                ? List.of()
                                : List.of("completion-ledger"),
                        applyAck,
                        false,
                        null
                );
        var payment =
                new com.rental.rental.dto.PaymentSettlementVerificationResponse(
                        settlementId,
                        checkoutId,
                        evidenceContract,
                        refundPaid,
                        additionalPaid,
                        refundPaid > 0L
                                ? "TEST_CONFIRMED"
                                : "TEST_NOT_REQUIRED",
                        additionalPaid > 0L
                                ? "TEST_CONFIRMED"
                                : "TEST_NOT_REQUIRED",
                        refundPaid > 0L
                                ? List.of("completion-refund")
                                : List.of(),
                        additionalPaid > 0L
                                ? List.of("completion-payment")
                                : List.of(),
                        java.time.Instant.now()
                );
        org.mockito.Mockito.when(
                completionEvidence.verifyForCompletion(settlementId)
        ).thenReturn(
                new RentalFinanceCompletionEvidenceClient.VerifiedCompletion(
                        billing, payment, finalEvidence
                )
        );
    }
    private void mockValidCompletion(UUID applyAck) {
        mockCompletion(
                "READY_FOR_COMPLETION",
                applyAck,
                0L,
                500000L,
                500000L,
                0L,
                0L,
                true,
                false,
                contractId
        );
    }
    private long completionCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM rental_finance_completions
                WHERE contract_id = ?
                """, Long.class, bytes(contractId));
    }
    private long releaseIntentCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM rental_property_release_intents
                WHERE contract_id = ?
                """, Long.class, bytes(contractId));
    }
    private String currentContractStatus() {
        return jdbc.queryForObject("""
                SELECT status
                FROM rental_contracts
                WHERE id = ?
                """, String.class, bytes(contractId));
    }
    private void assertCompletionNotCommitted() {
        assertEquals("ACTIVE", currentContractStatus());
        assertEquals(0L, completionCount());
        assertEquals(0L, releaseIntentCount());
    }
    @Test
    void financeCompletionEndsContractAndPersistsReleaseIntent() {
        UUID applyAck = fullyApplyDepositForCompletion();
        mockValidCompletion(applyAck);
        var ack = completionService.complete(
                contractId,
                settlementId,
                completionRequest(UUID.randomUUID())
        );
        assertEquals("COMPLETED", ack.status());
        assertEquals("ENDED", currentContractStatus());
        assertEquals(1L, completionCount());
        assertEquals(1L, releaseIntentCount());
        assertEquals(3L, ackCount());
        assertEquals(
                "AWAITING_OCCUPANCY_IDENTITY",
                jdbc.queryForObject("""
                        SELECT status
                        FROM rental_property_release_intents
                        WHERE contract_id = ?
                        """, String.class, bytes(contractId))
        );
    }
    @Test
    void financeCompletionRetryReturnsOriginalAck() {
        UUID applyAck = fullyApplyDepositForCompletion();
        mockValidCompletion(applyAck);
        var req = completionRequest(UUID.randomUUID());
        var first = completionService.complete(
                contractId, settlementId, req);
        var second = completionService.complete(
                contractId, settlementId, req);
        assertEquals(first, second);
        org.mockito.Mockito.verify(
                completionEvidence,
                org.mockito.Mockito.times(1)
        ).verifyForCompletion(settlementId);
        assertEquals(1L, completionCount());
        assertEquals(1L, releaseIntentCount());
        assertEquals(3L, ackCount());
    }
    @Test
    void financeCompletionRejectsOutstandingDebt() {
        UUID applyAck = fullyApplyDepositForCompletion();
        mockCompletion(
                "READY_FOR_COMPLETION",
                applyAck,
                100000L,
                500000L,
                500000L,
                0L,
                0L,
                true,
                false,
                contractId
        );
        assertThrows(ContractConflictException.class, () ->
                completionService.complete(
                        contractId,
                        settlementId,
                        completionRequest(UUID.randomUUID())));
        assertCompletionNotCommitted();
        assertEquals(2L, ackCount());
    }
    @Test
    void financeCompletionRejectsUnpaidRefund() {
        UUID applyAck = fullyApplyDepositForCompletion();
        mockCompletion(
                "READY_FOR_COMPLETION",
                applyAck,
                0L,
                500000L,
                400000L,
                0L,
                0L,
                true,
                false,
                contractId
        );
        assertThrows(ContractConflictException.class, () ->
                completionService.complete(
                        contractId,
                        settlementId,
                        completionRequest(UUID.randomUUID())));
        assertCompletionNotCommitted();
    }
    @Test
    void financeCompletionRejectsUnpaidAdditionalAmount() {
        UUID applyAck = fullyApplyDepositForCompletion();
        mockCompletion(
                "READY_FOR_COMPLETION",
                applyAck,
                0L,
                500000L,
                500000L,
                100000L,
                0L,
                true,
                false,
                contractId
        );
        assertThrows(ContractConflictException.class, () ->
                completionService.complete(
                        contractId,
                        settlementId,
                        completionRequest(UUID.randomUUID())));
        assertCompletionNotCommitted();
    }
    @Test
    void financeCompletionRejectsInvalidDepositApplyAck() {
        fullyApplyDepositForCompletion();
        mockValidCompletion(UUID.randomUUID());
        assertThrows(ContractConflictException.class, () ->
                completionService.complete(
                        contractId,
                        settlementId,
                        completionRequest(UUID.randomUUID())));
        assertCompletionNotCommitted();
    }
    @Test
    void financeCompletionRejectsMissingDepositApplyAck() {
        fullyApplyDepositForCompletion();
        mockValidCompletion(null);
        assertThrows(ContractConflictException.class, () ->
                completionService.complete(
                        contractId,
                        settlementId,
                        completionRequest(UUID.randomUUID())));
        assertCompletionNotCommitted();
    }
    @Test
    void financeCompletionRejectsUnresolvedDeposit() {
        createSettlementHold();
        assertThrows(ContractConflictException.class, () ->
                completionService.complete(
                        contractId,
                        settlementId,
                        completionRequest(UUID.randomUUID())));
        org.mockito.Mockito.verifyNoInteractions(
                completionEvidence
        );
        assertCompletionNotCommitted();
    }
    @Test
    void financeCompletionRejectsProcessingSettlement() {
        UUID applyAck = fullyApplyDepositForCompletion();
        mockCompletion(
                "PROCESSING",
                applyAck,
                0L,
                500000L,
                500000L,
                0L,
                0L,
                true,
                false,
                contractId
        );
        assertThrows(ContractConflictException.class, () ->
                completionService.complete(
                        contractId,
                        settlementId,
                        completionRequest(UUID.randomUUID())));
        assertCompletionNotCommitted();
    }
    @Test
    void financeCompletionRejectsMismatchedEvidenceIdentity() {
        UUID applyAck = fullyApplyDepositForCompletion();
        mockCompletion(
                "READY_FOR_COMPLETION",
                applyAck,
                0L,
                500000L,
                500000L,
                0L,
                0L,
                true,
                false,
                UUID.randomUUID()
        );
        assertThrows(ContractConflictException.class, () ->
                completionService.complete(
                        contractId,
                        settlementId,
                        completionRequest(UUID.randomUUID())));
        assertCompletionNotCommitted();
    }
    @Test
    void financeCompletionRejectsNonFinalEvidence() {
        UUID applyAck = fullyApplyDepositForCompletion();
        mockCompletion(
                "READY_FOR_COMPLETION",
                applyAck,
                0L,
                500000L,
                500000L,
                0L,
                0L,
                false,
                false,
                contractId
        );
        assertThrows(ContractConflictException.class, () ->
                completionService.complete(
                        contractId,
                        settlementId,
                        completionRequest(UUID.randomUUID())));
        assertCompletionNotCommitted();
    }
    @Test
    void financeCompletionWithoutDepositIsSupported() {
        jdbc.update("""
                DELETE FROM contract_deposits
                WHERE contract_id = ?
                """, bytes(contractId));
        jdbc.update("""
                UPDATE rental_contracts
                SET deposit_required = 0
                WHERE id = ?
                """, bytes(contractId));
        mockCompletion(
                "READY_FOR_COMPLETION",
                null,
                0L,
                0L,
                0L,
                150000L,
                150000L,
                true,
                true,
                contractId
        );
        var ack = completionService.complete(
                contractId,
                settlementId,
                completionRequest(UUID.randomUUID())
        );
        assertEquals("COMPLETED", ack.status());
        assertEquals("ENDED", currentContractStatus());
        assertEquals(1L, completionCount());
        assertEquals(1L, releaseIntentCount());
        assertEquals(1L, ackCount());
    }
    @Test
    void financeCompletionRollbackRestoresAllState() {
        UUID applyAck = fullyApplyDepositForCompletion();
        mockValidCompletion(applyAck);
        var req = completionRequest(UUID.randomUUID());
        assertThrows(
                IllegalStateException.class,
                () -> applicationTransaction()
                        .executeWithoutResult(status -> {
                            completionService.complete(
                                    contractId,
                                    settlementId,
                                    req);
                            assertEquals(1L, completionCount());
                            assertEquals(1L, releaseIntentCount());
                            throw new IllegalStateException(
                                    "Simulated completion failure");
                        })
        );
        assertCompletionNotCommitted();
        assertEquals(2L, ackCount());
        completionService.complete(
                contractId, settlementId, req);
        assertEquals("ENDED", currentContractStatus());
        assertEquals(1L, completionCount());
        assertEquals(1L, releaseIntentCount());
    }
    @Test
    void concurrentFinanceCompletionCreatesOneReleaseIntent()
            throws Exception {
        UUID applyAck = fullyApplyDepositForCompletion();
        mockValidCompletion(applyAck);
        var req = completionRequest(UUID.randomUUID());
        var executor = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var first = executor.submit(() -> {
                start.await();
                return completionService.complete(
                        contractId, settlementId, req);
            });
            var second = executor.submit(() -> {
                start.await();
                return completionService.complete(
                        contractId, settlementId, req);
            });
            start.countDown();
            assertEquals(
                    first.get(30, TimeUnit.SECONDS),
                    second.get(30, TimeUnit.SECONDS)
            );
            assertEquals("ENDED", currentContractStatus());
            assertEquals(1L, completionCount());
            assertEquals(1L, releaseIntentCount());
            assertEquals(3L, ackCount());
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(30, TimeUnit.SECONDS);
        }
    }
    // CHECKPOINT_D_TESTS_END

    // CHECKPOINT_E2_RELEASE_TESTS_BEGIN
    @Autowired
    private RentalPropertyReleaseService propertyReleases;
    @Autowired
    private RentalPropertyReleaseDispatcher releaseDispatcher;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.rental.rental.property.PropertyLifecycleClient
            releasePropertyClient;
    private record ReleaseFixture(
            UUID propertyId,
            UUID roomId,
            UUID occupancyId
    ) {}
    private UUID releaseUuid(byte[] data) {
        var buffer = java.nio.ByteBuffer.wrap(data);
        return new UUID(
                buffer.getLong(),
                buffer.getLong()
        );
    }
    private ReleaseFixture createAcknowledgedOccupancy() {
        UUID propertyId = UUID.randomUUID();
        UUID occupancyId = UUID.randomUUID();
        UUID tenantUserId = UUID.randomUUID();
        UUID roomId = releaseUuid(
                jdbc.queryForObject("""
                        SELECT room_id
                        FROM rental_contracts
                        WHERE id = ?
                        """,
                        byte[].class,
                        bytes(contractId))
        );
        jdbc.update("""
                UPDATE tenant_profiles
                SET user_id = ?
                WHERE id = ?
                """,
                bytes(tenantUserId),
                bytes(tenantId)
        );
        jdbc.update("""
                INSERT INTO rental_property_activation_intents
                    (operation_id, contract_id, property_id,
                     room_id, occupancy_id, tenant_user_id,
                     hold_id, contract_version, status,
                     acknowledged_at)
                VALUES (?, ?, ?, ?, ?, ?, NULL, 0,
                        'ACKNOWLEDGED', UTC_TIMESTAMP(6))
                """,
                bytes(UUID.randomUUID()),
                bytes(contractId),
                bytes(propertyId),
                bytes(roomId),
                bytes(occupancyId),
                bytes(tenantUserId)
        );
        return new ReleaseFixture(
                propertyId,
                roomId,
                occupancyId
        );
    }
    private ReleaseFixture completedReleaseFixture() {
        var fixture = createAcknowledgedOccupancy();
        UUID applyAck = fullyApplyDepositForCompletion();
        mockValidCompletion(applyAck);
        completionService.complete(
                contractId,
                settlementId,
                completionRequest(UUID.randomUUID())
        );
        return fixture;
    }
    private String releaseStatus() {
        return jdbc.queryForObject("""
                SELECT status
                FROM rental_property_release_intents
                WHERE contract_id = ?
                """,
                String.class,
                bytes(contractId)
        );
    }
    private com.rental.rental.property.PropertyLifecycleAck
            availableAck(
                    RentalPropertyReleaseService.ReleaseIntent
                            intent) {
        var request = intent.request();
        return new com.rental.rental.property.PropertyLifecycleAck(
                request.operationId(),
                request.contractId(),
                request.propertyId(),
                intent.roomId(),
                request.occupancyId(),
                "AVAILABLE",
                java.time.Instant.now()
        );
    }
    private void mockValidPropertyRelease() {
        org.mockito.Mockito.doAnswer(invocation -> {
            UUID roomId = invocation.getArgument(0);
            com.rental.rental.property.PropertyReleaseRequest request =
                    invocation.getArgument(1);
            return new com.rental.rental.property.PropertyLifecycleAck(
                    request.operationId(),
                    request.contractId(),
                    request.propertyId(),
                    roomId,
                    request.occupancyId(),
                    "AVAILABLE",
                    java.time.Instant.now()
            );
        }).when(releasePropertyClient).release(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any()
        );
    }
    @Test
    void propertyReleaseRequiresCompletedFinance() {
        createAcknowledgedOccupancy();
        assertThrows(
                ContractConflictException.class,
                () -> releaseDispatcher.dispatch(contractId)
        );
        assertEquals("ACTIVE", currentContractStatus());
        assertEquals(0L, releaseIntentCount());
        org.mockito.Mockito.verifyNoInteractions(
                releasePropertyClient);
    }
    @Test
    void propertyReleaseBindsOriginalOccupancyIdentity() {
        var fixture = completedReleaseFixture();
        var intent = propertyReleases.prepare(contractId);
        assertEquals("ENDED", currentContractStatus());
        assertEquals("PENDING", intent.status());
        assertEquals(
                fixture.propertyId(),
                intent.request().propertyId()
        );
        assertEquals(
                fixture.occupancyId(),
                intent.request().occupancyId()
        );
        assertEquals(
                fixture.roomId(),
                intent.roomId()
        );
        assertEquals(
                contractId,
                intent.request().contractId()
        );
        assertEquals(1L, releaseIntentCount());
    }
    @Test
    void propertyReleasePrepareIsIdempotent() {
        completedReleaseFixture();
        var first = propertyReleases.prepare(contractId);
        var second = propertyReleases.prepare(contractId);
        assertEquals(first, second);
        assertEquals(1L, releaseIntentCount());
    }
    @Test
    void propertyReleaseRequiresVerifiedOccupancy() {
        UUID applyAck = fullyApplyDepositForCompletion();
        mockValidCompletion(applyAck);
        completionService.complete(
                contractId,
                settlementId,
                completionRequest(UUID.randomUUID())
        );
        assertThrows(
                ContractConflictException.class,
                () -> releaseDispatcher.dispatch(contractId)
        );
        assertEquals(
                "AWAITING_OCCUPANCY_IDENTITY",
                releaseStatus()
        );
        org.mockito.Mockito.verifyNoInteractions(
                releasePropertyClient);
    }
    @Test
    void propertyReleasePersistsAvailableAck() {
        completedReleaseFixture();
        mockValidPropertyRelease();
        releaseDispatcher.dispatch(contractId);
        assertEquals("ENDED", currentContractStatus());
        assertEquals("ACKNOWLEDGED", releaseStatus());
        assertEquals(1L, releaseIntentCount());
        assertEquals(1L, completionCount());
        assertEquals(3L, ackCount());
        assertNotNull(
                jdbc.queryForObject("""
                        SELECT acknowledged_at
                        FROM rental_property_release_intents
                        WHERE contract_id = ?
                        """,
                        java.sql.Timestamp.class,
                        bytes(contractId))
        );
    }
    @Test
    void propertyReleaseReplayDoesNotDispatchAgain() {
        completedReleaseFixture();
        mockValidPropertyRelease();
        releaseDispatcher.dispatch(contractId);
        releaseDispatcher.dispatch(contractId);
        org.mockito.Mockito.verify(
                releasePropertyClient,
                org.mockito.Mockito.times(1)
        ).release(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any()
        );
        assertEquals("ACKNOWLEDGED", releaseStatus());
        assertEquals(1L, releaseIntentCount());
    }
    @Test
    void propertyReleaseTimeoutPreservesOperationIdentity() {
        completedReleaseFixture();
        var original = propertyReleases.prepare(contractId);
        org.mockito.Mockito.when(
                releasePropertyClient.release(
                        original.roomId(),
                        original.request())
        ).thenThrow(
                new IllegalStateException(
                        "Simulated lost Property response")
        );
        assertThrows(
                IllegalStateException.class,
                () -> releaseDispatcher.dispatch(contractId)
        );
        assertEquals("PENDING", releaseStatus());
        assertEquals("ENDED", currentContractStatus());
        assertEquals(
                original,
                propertyReleases.prepare(contractId)
        );
        org.mockito.Mockito.doReturn(
                availableAck(original)
        ).when(releasePropertyClient).release(
                original.roomId(),
                original.request()
        );
        releaseDispatcher.dispatch(contractId);
        assertEquals("ACKNOWLEDGED", releaseStatus());
        org.mockito.Mockito.verify(
                releasePropertyClient,
                org.mockito.Mockito.times(2)
        ).release(
                original.roomId(),
                original.request()
        );
    }
    @Test
    void propertyReleaseRejectsWrongOccupancyAck() {
        completedReleaseFixture();
        var intent = propertyReleases.prepare(contractId);
        var valid = availableAck(intent);
        var wrong =
                new com.rental.rental.property.PropertyLifecycleAck(
                        valid.operationId(),
                        valid.contractId(),
                        valid.propertyId(),
                        valid.roomId(),
                        UUID.randomUUID(),
                        "AVAILABLE",
                        valid.appliedAt()
                );
        assertThrows(
                ContractConflictException.class,
                () -> propertyReleases.acknowledge(
                        contractId, wrong)
        );
        assertEquals("PENDING", releaseStatus());
        assertEquals("ENDED", currentContractStatus());
    }
    @Test
    void propertyReleaseRejectsOccupiedAck() {
        completedReleaseFixture();
        var intent = propertyReleases.prepare(contractId);
        var valid = availableAck(intent);
        var wrong =
                new com.rental.rental.property.PropertyLifecycleAck(
                        valid.operationId(),
                        valid.contractId(),
                        valid.propertyId(),
                        valid.roomId(),
                        valid.occupancyId(),
                        "OCCUPIED",
                        valid.appliedAt()
                );
        assertThrows(
                ContractConflictException.class,
                () -> propertyReleases.acknowledge(
                        contractId, wrong)
        );
        assertEquals("PENDING", releaseStatus());
    }
    @Test
    void propertyReleaseAckRollbackAllowsSafeRetry() {
        completedReleaseFixture();
        var intent = propertyReleases.prepare(contractId);
        var ack = availableAck(intent);
        assertThrows(
                IllegalStateException.class,
                () -> applicationTransaction()
                        .executeWithoutResult(status -> {
                            propertyReleases.acknowledge(
                                    contractId, ack);
                            assertEquals(
                                    "ACKNOWLEDGED",
                                    releaseStatus()
                            );
                            throw new IllegalStateException(
                                    "Simulated release ACK rollback");
                        })
        );
        assertEquals("PENDING", releaseStatus());
        propertyReleases.acknowledge(
                contractId, ack);
        assertEquals("ACKNOWLEDGED", releaseStatus());
        assertEquals("ENDED", currentContractStatus());
        assertEquals(1L, releaseIntentCount());
    }
    // CHECKPOINT_E2_RELEASE_TESTS_END

    // CHECKPOINT_F_APPLY_CONTRACT_TESTS_BEGIN
    private com.rental.rental.dto.DepositApplyRequest
            detailedApplyRequest(
                    UUID operationId,
                    long debt,
                    long deduction,
                    long refund,
                    List<String> billingRefs,
                    List<String> paymentRefs) {
        return new com.rental.rental.dto.DepositApplyRequest(
                operationId,
                checkoutId,
                1L,
                debt,
                deduction,
                refund,
                billingRefs,
                paymentRefs
        );
    }
    @Test
    void applyRejectsRequestAmountDifferentFromVerifiedFinance() {
        createSettlementHold();
        mockValidApply();
        var request = detailedApplyRequest(
                UUID.randomUUID(),
                100000L,
                200000L,
                200000L,
                List.of("ledger-1"),
                List.of("refund-1")
        );
        assertThrows(
                ContractConflictException.class,
                () -> settlementService.apply(
                        contractId, settlementId, request)
        );
        assertStillHeld();
    }
    @Test
    void applyRejectsDifferentBillingLedgerReferences() {
        createSettlementHold();
        mockValidApply();
        var request = detailedApplyRequest(
                UUID.randomUUID(),
                200000L,
                100000L,
                200000L,
                List.of("incorrect-ledger"),
                List.of("refund-1")
        );
        assertThrows(
                ContractConflictException.class,
                () -> settlementService.apply(
                        contractId, settlementId, request)
        );
        assertStillHeld();
    }
    @Test
    void applyRejectsDifferentPaymentEvidenceReferences() {
        createSettlementHold();
        mockValidApply();
        var request = detailedApplyRequest(
                UUID.randomUUID(),
                200000L,
                100000L,
                200000L,
                List.of("ledger-1"),
                List.of("incorrect-refund")
        );
        assertThrows(
                ContractConflictException.class,
                () -> settlementService.apply(
                        contractId, settlementId, request)
        );
        assertStillHeld();
    }
    @Test
    void applyReplayRejectsChangedFinancialAmounts() {
        createSettlementHold();
        mockValidApply();
        UUID operationId = UUID.randomUUID();
        settlementService.apply(
                contractId,
                settlementId,
                applyRequest(operationId, 1L)
        );
        var changed = detailedApplyRequest(
                operationId,
                100000L,
                200000L,
                200000L,
                List.of("ledger-1"),
                List.of("refund-1")
        );
        assertThrows(
                ContractConflictException.class,
                () -> settlementService.apply(
                        contractId, settlementId, changed)
        );
        assertEquals(2L, ackCount());
        assertEquals(
                2L,
                balances.getBalance(contractId).balanceVersion()
        );
        org.mockito.Mockito.verify(
                financeEvidence,
                org.mockito.Mockito.times(1)
        ).verifyForApply(settlementId);
    }
    @Test
    void applyReplayRejectsChangedEvidenceReferences() {
        createSettlementHold();
        mockValidApply();
        UUID operationId = UUID.randomUUID();
        settlementService.apply(
                contractId,
                settlementId,
                applyRequest(operationId, 1L)
        );
        var changed = detailedApplyRequest(
                operationId,
                200000L,
                100000L,
                200000L,
                List.of("different-ledger"),
                List.of("refund-1")
        );
        assertThrows(
                ContractConflictException.class,
                () -> settlementService.apply(
                        contractId, settlementId, changed)
        );
        assertEquals(2L, ackCount());
        org.mockito.Mockito.verify(
                financeEvidence,
                org.mockito.Mockito.times(1)
        ).verifyForApply(settlementId);
    }
    @Test
    void applyRejectsDuplicateEvidenceBeforeCallingFinance() {
        createSettlementHold();
        var request = detailedApplyRequest(
                UUID.randomUUID(),
                200000L,
                100000L,
                200000L,
                List.of("ledger-1", "ledger-1"),
                List.of("refund-1")
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> settlementService.apply(
                        contractId, settlementId, request)
        );
        org.mockito.Mockito.verifyNoInteractions(
                financeEvidence);
        assertStillHeld();
    }
    // CHECKPOINT_F_APPLY_CONTRACT_TESTS_END

    // CHECKPOINT_G2_RELEASE_TESTS_BEGIN
    @Autowired
    private RentalPropertyLifecycleRetryService lifecycleRetries;
    @Test
    void lifecycleWorkerDispatchesCommittedReleaseIntent() {
        completedReleaseFixture();
        mockValidPropertyRelease();
        lifecycleRetries.runOnce(20);
        assertEquals("ENDED", currentContractStatus());
        assertEquals("ACKNOWLEDGED", releaseStatus());
        assertEquals(1L, releaseIntentCount());
        org.mockito.Mockito.verify(
                releasePropertyClient,
                org.mockito.Mockito.times(1)
        ).release(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any()
        );
        lifecycleRetries.runOnce(20);
        org.mockito.Mockito.verify(
                releasePropertyClient,
                org.mockito.Mockito.times(1)
        ).release(
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any()
        );
    }
    @Test
    void lifecycleWorkerDoesNotDispatchLegacyReleaseWithoutIdentity() {
        UUID applyAck = fullyApplyDepositForCompletion();
        mockValidCompletion(applyAck);
        completionService.complete(
                contractId,
                settlementId,
                completionRequest(UUID.randomUUID())
        );
        lifecycleRetries.runOnce(20);
        assertEquals(
                "AWAITING_OCCUPANCY_IDENTITY",
                releaseStatus()
        );
        assertEquals("ENDED", currentContractStatus());
        org.mockito.Mockito.verifyNoInteractions(
                releasePropertyClient);
    }
    // CHECKPOINT_G2_RELEASE_TESTS_END

    // CHECKPOINT_G3_FINANCE_TESTS_BEGIN
    @Autowired
    private RentalFinanceQueryService financeQueries;
    @Test
    void concurrentPropertyReleaseRetainsOneDurableIntent()
            throws Exception {
        completedReleaseFixture();
        var original = propertyReleases.prepare(contractId);
        mockValidPropertyRelease();
        var executor =
                java.util.concurrent.Executors
                        .newFixedThreadPool(2);
        var start =
                new java.util.concurrent.CountDownLatch(1);
        try {
            var first = executor.submit(() -> {
                start.await();
                releaseDispatcher.dispatch(contractId);
                return true;
            });
            var second = executor.submit(() -> {
                start.await();
                releaseDispatcher.dispatch(contractId);
                return true;
            });
            start.countDown();
            assertTrue(first.get(
                    30,
                    java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(second.get(
                    30,
                    java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("ENDED", currentContractStatus());
            assertEquals("ACKNOWLEDGED", releaseStatus());
            assertEquals(1L, releaseIntentCount());
            assertEquals(1L, completionCount());
            assertEquals(
                    original.request(),
                    propertyReleases.prepare(contractId)
                            .request());
            org.mockito.Mockito.verify(
                    releasePropertyClient,
                    org.mockito.Mockito.atLeastOnce()
            ).release(
                    original.roomId(),
                    original.request()
            );
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(
                    30,
                    java.util.concurrent.TimeUnit.SECONDS);
        }
    }
    @Test
    void financeOperationQueryReturnsOriginalDurableAck() {
        UUID operationId = UUID.randomUUID();
        var ack = service.hold(
                contractId,
                settlementId,
                request(operationId, 0L, 500000L)
        );
        var queried = financeQueries.operation(
                contractId,
                operationId);
        assertEquals(ack, queried);
        assertEquals(1L, ackCount());
    }
    @Test
    void financeOperationQueryRejectsAnotherContract() {
        UUID operationId = UUID.randomUUID();
        service.hold(
                contractId,
                settlementId,
                request(operationId, 0L, 500000L)
        );
        assertThrows(
                com.rental.rental.exception
                        .ResourceNotFoundException.class,
                () -> financeQueries.operation(
                        UUID.randomUUID(),
                        operationId)
        );
        assertEquals(1L, ackCount());
    }
    @Test
    void financeOperationQueryRejectsUnknownOperation() {
        assertThrows(
                com.rental.rental.exception
                        .ResourceNotFoundException.class,
                () -> financeQueries.operation(
                        contractId,
                        UUID.randomUUID())
        );
    }
    @Test
    void checkoutContextReturnsVerifiedOccupancyIdentity() {
        var occupancy = createAcknowledgedOccupancy();
        var context = financeQueries.checkoutContext(
                contractId);
        assertEquals(contractId, context.contractId());
        assertEquals(checkoutId, context.checkoutId());
        assertEquals(
                occupancy.propertyId(),
                context.propertyId());
        assertEquals(
                occupancy.roomId(),
                context.roomId());
        assertNotNull(context.tenantUserId());
        assertNotNull(context.checkoutDate());
        assertNotNull(context.usedRoomOnCheckoutDate());
        assertNotNull(context.handoverConfirmedAt());
        assertEquals("ACTIVE", context.contractStatus());
    }
    @Test
    void checkoutContextRejectsMissingOccupancyIdentity() {
        assertThrows(
                ContractConflictException.class,
                () -> financeQueries.checkoutContext(
                        contractId)
        );
    }
    @Test
    void financeCompletionAckCanBeQueriedAfterContractEnds() {
        createAcknowledgedOccupancy();
        UUID applyAck = fullyApplyDepositForCompletion();
        mockValidCompletion(applyAck);
        UUID operationId = UUID.randomUUID();
        var ack = completionService.complete(
                contractId,
                settlementId,
                completionRequest(operationId)
        );
        var queried = financeQueries.operation(
                contractId,
                operationId);
        assertEquals(ack, queried);
        assertEquals("COMPLETED", queried.status());
        assertEquals("ENDED", currentContractStatus());
        assertEquals(1L, completionCount());
        assertEquals(1L, releaseIntentCount());
    }
    // CHECKPOINT_G3_FINANCE_TESTS_END
}
