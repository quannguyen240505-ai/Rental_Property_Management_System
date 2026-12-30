package com.rental.rental.service;

import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.access.RentalContractAccessService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.nio.ByteBuffer;
import java.sql.Date;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("integration")
class ContractActivationConcurrencyIT {

    @Autowired
    private ContractActivationService activationService;

    @MockitoBean
    private RentalContractAccessService contractAccessService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private UUID roomId;
    private UUID tenantId;
    private UUID contractA;
    private UUID contractB;

    private byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16)
                .putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits())
                .array();
    }

    @BeforeEach
    void setUp() {
        String database = jdbcTemplate.queryForObject(
                "SELECT DATABASE()", String.class
        );

        assertEquals("rental_test", database,
                "Integration Test must use rental_test");

        roomId = UUID.randomUUID();
        tenantId = UUID.randomUUID();
        contractA = UUID.randomUUID();
        contractB = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO tenant_profiles (id, full_name)
                VALUES (?, ?)
                """,
                bytes(tenantId),
                "Integration Test Tenant"
        );

        insertContract(contractA);
        insertContract(contractB);
    }

    private void insertContract(UUID contractId) {
        jdbcTemplate.update(
                """
                INSERT INTO rental_contracts
                (id, room_id, tenant_profile_id, status,
                 start_date, end_date, rent_amount,
                 deposit_required, version)
                VALUES (?, ?, ?, 'DRAFT', ?, ?, ?, ?, 0)
                """,
                bytes(contractId),
                bytes(roomId),
                bytes(tenantId),
                Date.valueOf(LocalDate.of(2027, 1, 1)),
                Date.valueOf(LocalDate.of(2027, 2, 1)),
                5_000_000L,
                1_000_000L
        );

        // Existing activation scenarios require an explicitly confirmed fee set.
        // Empty confirmed fees are distinct from UNSPECIFIED.
        jdbcTemplate.update(
                """
                UPDATE rental_contracts
                SET applicable_fees = JSON_ARRAY(),
                    applicable_fees_status = 'CONFIRMED',
                    applicable_fees_version = 1,
                    applicable_fees_fingerprint = '4f53cda18c2baa0c0354bb5f9a3ecbe5ed12ab4d8e11ba873c2f11161202b945',
                    applicable_fees_confirmed_at = CURRENT_TIMESTAMP(6),
                    applicable_fees_confirmed_by = ?
                WHERE id = ?
                """,
                bytes(UUID.randomUUID()),
                bytes(contractId)
        );
        jdbcTemplate.update(
                """
                INSERT INTO contract_deposits
                (id, contract_id, applied_amount)
                VALUES (?, ?, ?)
                """,
                bytes(UUID.randomUUID()),
                bytes(contractId),
                1_000_000L
        );
    }

    @Test
    void onlyOneOverlappingContractCanBeActivated()
            throws Exception {
        prepareLifecycleFixture();
        mockLifecycleOccupy();


        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        CountDownLatch start = new CountDownLatch(1);

        try {
            Future<Boolean> first = executor.submit(() -> {
                start.await();
                return tryActivate(contractA);
            });

            Future<Boolean> second = executor.submit(() -> {
                start.await();
                return tryActivate(contractB);
            });

            start.countDown();

            boolean resultA =
                    first.get(30, TimeUnit.SECONDS);

            boolean resultB =
                    second.get(30, TimeUnit.SECONDS);

            assertNotEquals(resultA, resultB,
                    "Exactly one activation must succeed");

            Integer activeCount =
                    jdbcTemplate.queryForObject(
                            """
                            SELECT COUNT(*)
                            FROM rental_contracts
                            WHERE room_id = ?
                              AND status = 'ACTIVE'
                            """,
                            Integer.class,
                            bytes(roomId)
                    );

            assertEquals(1, activeCount);

        } finally {
            executor.shutdownNow();
        }
    }

    private boolean tryActivate(UUID contractId) {
        try {
            authenticateLifecycleOwner();
            try {
                activationService.activate(contractId);
            } finally {
                org.springframework.security.core.context
                        .SecurityContextHolder.clearContext();
            }
            return true;
        } catch (ContractConflictException ex) {
            return false;
        }
    }

    @AfterEach
    void cleanUp() {
        if (contractA == null || contractB == null) {
            return;
        }

        jdbcTemplate.update("""
                DELETE FROM rental_property_activation_intents
                WHERE contract_id IN (?, ?)
                """,
                bytes(contractA),
                bytes(contractB));
        jdbcTemplate.update(
                """
                DELETE FROM contract_deposits
                WHERE contract_id IN (?, ?)
                """,
                bytes(contractA),
                bytes(contractB)
        );

        jdbcTemplate.update(
                """
                DELETE FROM billing_period_snapshots
                WHERE contract_id IN (?, ?)
                """,
                bytes(contractA),
                bytes(contractB)
        );

        jdbcTemplate.update("""
                DELETE FROM rental_deposit_balances
                WHERE contract_id IN (?, ?)
                """, bytes(contractA), bytes(contractB));

        jdbcTemplate.update(
                """
                DELETE FROM rental_contracts
                WHERE id IN (?, ?)
                """,
                bytes(contractA),
                bytes(contractB)
        );

        jdbcTemplate.update(
                "DELETE FROM room_activation_locks WHERE room_id = ?",
                bytes(roomId)
        );

        jdbcTemplate.update(
                "DELETE FROM tenant_profiles WHERE id = ?",
                bytes(tenantId)
        );
    }

    // CHECKPOINT_E1_TESTS_BEGIN
    @Autowired
    private RentalPropertyActivationService lifecycle;
    @MockitoBean
    private com.rental.rental.property.PropertyVerificationClient
            propertyVerification;
    private final UUID propertyId = UUID.randomUUID();
    private final UUID authUserId = UUID.randomUUID();
    private void prepareLifecycleFixture() {
        jdbcTemplate.update("""
                UPDATE tenant_profiles
                SET user_id = ?
                WHERE id = ?
                """,
                bytes(authUserId),
                bytes(tenantId)
        );
        authenticateLifecycleOwner();
        org.mockito.Mockito.when(
                propertyVerification.getContractEligibility(
                        org.mockito.ArgumentMatchers.eq(roomId),
                        org.mockito.ArgumentMatchers.anyString()
                )
        ).thenReturn(
                new com.rental.rental.property
                        .RoomContractEligibilityResponse(
                        roomId,
                        propertyId,
                        "AVAILABLE",
                        true,
                        null,
                        false,
                        null,
                        null,
                        null
                )
        );
    }
    private void authenticateLifecycleOwner() {
        var auth =
                new org.springframework.security.authentication
                        .UsernamePasswordAuthenticationToken(
                        "test-owner",
                        "unused",
                        java.util.List.of(
                                new org.springframework.security.core
                                        .authority.SimpleGrantedAuthority(
                                        "ROLE_OWNER"))
                );
        org.springframework.security.core.context
                .SecurityContextHolder.getContext()
                .setAuthentication(auth);
    }
    @AfterEach
    void clearLifecycleAuthentication() {
        org.springframework.security.core.context
                .SecurityContextHolder.clearContext();
    }
    private com.rental.rental.property.PropertyLifecycleAck
            occupiedAck(
                    RentalPropertyActivationService.ActivationIntent
                            intent) {
        var request = intent.request();
        return new com.rental.rental.property.PropertyLifecycleAck(
                request.operationId(),
                request.contractId(),
                request.propertyId(),
                intent.roomId(),
                request.occupancyId(),
                "OCCUPIED",
                java.time.Instant.now()
        );
    }
    private String lifecycleStatus(UUID contractId) {
        return jdbcTemplate.queryForObject("""
                SELECT status
                FROM rental_contracts
                WHERE id = ?
                """,
                String.class,
                bytes(contractId)
        );
    }
    private long activationCount(UUID contractId) {
        return jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                FROM rental_property_activation_intents
                WHERE contract_id = ?
                """,
                Long.class,
                bytes(contractId)
        );
    }
    private long billingSnapshotCount(UUID contractId) {
        return jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                FROM billing_period_snapshots
                WHERE contract_id = ?
                """,
                Long.class,
                bytes(contractId)
        );
    }
    @Test
    void activationIntentKeepsContractDraft() {
        prepareLifecycleFixture();
        var intent = lifecycle.prepare(contractA);
        assertEquals("DRAFT", lifecycleStatus(contractA));
        assertEquals("PENDING", intent.status());
        assertEquals(
                authUserId,
                intent.request().tenantUserId()
        );
        assertEquals(
                propertyId,
                intent.request().propertyId()
        );
        assertNotNull(intent.request().operationId());
        assertNotNull(intent.request().occupancyId());
        assertNull(intent.request().holdId());
        assertEquals(1L, activationCount(contractA));
        assertEquals(0L, billingSnapshotCount(contractA));
    }
    @Test
    void activationRetryPreservesOperationAndOccupancyIds() {
        prepareLifecycleFixture();
        var first = lifecycle.prepare(contractA);
        var retry = lifecycle.prepare(contractA);
        assertEquals(first, retry);
        assertEquals(1L, activationCount(contractA));
        org.mockito.Mockito.verify(
                propertyVerification,
                org.mockito.Mockito.times(1)
        ).getContractEligibility(
                org.mockito.ArgumentMatchers.eq(roomId),
                org.mockito.ArgumentMatchers.anyString()
        );
    }
    @Test
    void occupiedAckActivatesContractAndInitializesBilling() {
        prepareLifecycleFixture();
        var intent = lifecycle.prepare(contractA);
        var result = lifecycle.acknowledge(
                contractA,
                occupiedAck(intent)
        );
        assertEquals(
                com.rental.rental.entity.ContractStatus.ACTIVE,
                result.getStatus()
        );
        assertEquals("ACTIVE", lifecycleStatus(contractA));
        assertEquals(1L, billingSnapshotCount(contractA));
        assertEquals(
                "ACKNOWLEDGED",
                jdbcTemplate.queryForObject("""
                        SELECT status
                        FROM rental_property_activation_intents
                        WHERE contract_id = ?
                        """,
                        String.class,
                        bytes(contractA))
        );
    }
    @Test
    void occupiedAckRetryDoesNotDuplicateBillingPeriod() {
        prepareLifecycleFixture();
        var intent = lifecycle.prepare(contractA);
        var ack = occupiedAck(intent);
        lifecycle.acknowledge(contractA, ack);
        lifecycle.acknowledge(contractA, ack);
        assertEquals("ACTIVE", lifecycleStatus(contractA));
        assertEquals(1L, billingSnapshotCount(contractA));
        assertEquals(1L, activationCount(contractA));
    }
    @Test
    void activationRejectsTenantWithoutAuthIdentity() {
        prepareLifecycleFixture();
        jdbcTemplate.update("""
                UPDATE tenant_profiles
                SET user_id = NULL
                WHERE id = ?
                """, bytes(tenantId));
        assertThrows(
                ContractConflictException.class,
                () -> lifecycle.prepare(contractA)
        );
        assertEquals("DRAFT", lifecycleStatus(contractA));
        assertEquals(0L, activationCount(contractA));
    }
    @Test
    void pendingActivationBlocksSecondContractForSameRoom() {
        prepareLifecycleFixture();
        lifecycle.prepare(contractA);
        assertThrows(
                ContractConflictException.class,
                () -> lifecycle.prepare(contractB)
        );
        assertEquals("DRAFT", lifecycleStatus(contractA));
        assertEquals("DRAFT", lifecycleStatus(contractB));
        assertEquals(1L, activationCount(contractA));
        assertEquals(0L, activationCount(contractB));
    }
    @Test
    void occupiedAckRejectsWrongOccupancyIdentity() {
        prepareLifecycleFixture();
        var intent = lifecycle.prepare(contractA);
        var valid = occupiedAck(intent);
        var wrong =
                new com.rental.rental.property.PropertyLifecycleAck(
                        valid.operationId(),
                        valid.contractId(),
                        valid.propertyId(),
                        valid.roomId(),
                        UUID.randomUUID(),
                        "OCCUPIED",
                        valid.appliedAt()
                );
        assertThrows(
                ContractConflictException.class,
                () -> lifecycle.acknowledge(contractA, wrong)
        );
        assertEquals("DRAFT", lifecycleStatus(contractA));
        assertEquals(0L, billingSnapshotCount(contractA));
    }
    @Test
    void occupiedAckRejectsStaleContractVersion() {
        prepareLifecycleFixture();
        var intent = lifecycle.prepare(contractA);
        jdbcTemplate.update("""
                UPDATE rental_contracts
                SET version = version + 1
                WHERE id = ?
                """, bytes(contractA));
        assertThrows(
                ContractConflictException.class,
                () -> lifecycle.acknowledge(
                        contractA,
                        occupiedAck(intent))
        );
        assertEquals("DRAFT", lifecycleStatus(contractA));
        assertEquals(0L, billingSnapshotCount(contractA));
    }
    @Test
    void reservedRoomRequiresMatchingApprovedHold() {
        prepareLifecycleFixture();
        UUID holdId = UUID.randomUUID();
        jdbcTemplate.update("""
                UPDATE rental_contracts
                SET hold_id = ?
                WHERE id = ?
                """,
                bytes(holdId),
                bytes(contractA)
        );
        org.mockito.Mockito.when(
                propertyVerification.getContractEligibility(
                        org.mockito.ArgumentMatchers.eq(roomId),
                        org.mockito.ArgumentMatchers.anyString()
                )
        ).thenReturn(
                new com.rental.rental.property
                        .RoomContractEligibilityResponse(
                        roomId,
                        propertyId,
                        "RESERVED",
                        true,
                        null,
                        true,
                        holdId,
                        "APPROVED",
                        authUserId
                )
        );
        var intent = lifecycle.prepare(contractA);
        assertEquals(
                holdId,
                intent.request().holdId()
        );
        assertEquals(
                authUserId,
                intent.request().tenantUserId()
        );
        assertEquals("DRAFT", lifecycleStatus(contractA));
    }
    @Test
    void reservedRoomRejectsDifferentHoldCustomer() {
        prepareLifecycleFixture();
        UUID holdId = UUID.randomUUID();
        jdbcTemplate.update("""
                UPDATE rental_contracts
                SET hold_id = ?
                WHERE id = ?
                """,
                bytes(holdId),
                bytes(contractA)
        );
        org.mockito.Mockito.when(
                propertyVerification.getContractEligibility(
                        org.mockito.ArgumentMatchers.eq(roomId),
                        org.mockito.ArgumentMatchers.anyString()
                )
        ).thenReturn(
                new com.rental.rental.property
                        .RoomContractEligibilityResponse(
                        roomId,
                        propertyId,
                        "RESERVED",
                        true,
                        null,
                        true,
                        holdId,
                        "APPROVED",
                        UUID.randomUUID()
                )
        );
        assertThrows(
                ContractConflictException.class,
                () -> lifecycle.prepare(contractA)
        );
        assertEquals(0L, activationCount(contractA));
        assertEquals("DRAFT", lifecycleStatus(contractA));
    }
    // CHECKPOINT_E1_TESTS_END

    // CHECKPOINT_E2_TESTS_BEGIN
    @MockitoBean
    private com.rental.rental.property.PropertyLifecycleClient
            propertyLifecycleClient;
    private void mockLifecycleOccupy() {
        org.mockito.Mockito.when(
                propertyLifecycleClient.occupy(
                        org.mockito.ArgumentMatchers.eq(roomId),
                        org.mockito.ArgumentMatchers.any()
                )
        ).thenAnswer(invocation -> {
            com.rental.rental.property.PropertyOccupyRequest req =
                    invocation.getArgument(1);
            return new com.rental.rental.property.PropertyLifecycleAck(
                    req.operationId(),
                    req.contractId(),
                    req.propertyId(),
                    roomId,
                    req.occupancyId(),
                    "OCCUPIED",
                    java.time.Instant.now()
            );
        });
    }
    @Test
    void activationOrchestratorRequiresPropertyAck() {
        prepareLifecycleFixture();
        mockLifecycleOccupy();
        activationService.activate(contractA);
        assertEquals("ACTIVE", lifecycleStatus(contractA));
        assertEquals(1L, activationCount(contractA));
        assertEquals(1L, billingSnapshotCount(contractA));
    }
    private java.util.List<java.util.Map<String, Object>> depositSnapshot(UUID contractId) {
        return jdbcTemplate.queryForList("""
                SELECT HEX(d.id) AS deposit_id, HEX(d.source_receipt_id) AS receipt_id,
                       d.applied_amount, d.created_at, d.updated_at,
                       b.balance_version, b.consumed_amount, b.refunded_amount
                FROM contract_deposits d
                JOIN rental_deposit_balances b ON b.contract_id = d.contract_id
                WHERE d.contract_id = ?
                ORDER BY d.id
                """, bytes(contractId));
    }

    @Test
    void activationTimeoutKeepsCommittedIntentDraftAndDepositRecords() {
        prepareLifecycleFixture();
        jdbcTemplate.update("""
                INSERT INTO rental_deposit_balances
                    (contract_id, balance_version, consumed_amount, refunded_amount)
                VALUES (?, 2, 0, 0)
                """, bytes(contractA));
        var depositsBefore = depositSnapshot(contractA);
        assertEquals(1, depositsBefore.size());
        org.mockito.Mockito.when(
                propertyLifecycleClient.occupy(
                        org.mockito.ArgumentMatchers.eq(roomId),
                        org.mockito.ArgumentMatchers.any()
                )
        ).thenThrow(new IllegalStateException(
                "Simulated Property timeout"));
        assertThrows(
                IllegalStateException.class,
                () -> activationService.activate(contractA)
        );
        assertEquals("DRAFT", lifecycleStatus(contractA));
        assertEquals(1L, activationCount(contractA));
        assertEquals(0L, billingSnapshotCount(contractA));
        assertEquals(depositsBefore, depositSnapshot(contractA));
        var original = lifecycle.prepare(contractA);
        mockLifecycleOccupy();
        activationService.activate(contractA);
        assertEquals("ACTIVE", lifecycleStatus(contractA));
        assertEquals(1L, activationCount(contractA));
        assertEquals(1L, billingSnapshotCount(contractA));
        assertEquals(depositsBefore, depositSnapshot(contractA));
        org.mockito.Mockito.verify(
                propertyLifecycleClient,
                org.mockito.Mockito.times(2)
        ).occupy(roomId, original.request());
    }
    @Test
    void activationReplayDoesNotCallPropertyAgain() {
        prepareLifecycleFixture();
        mockLifecycleOccupy();
        activationService.activate(contractA);
        activationService.activate(contractA);
        org.mockito.Mockito.verify(
                propertyLifecycleClient,
                org.mockito.Mockito.times(1)
        ).occupy(
                org.mockito.ArgumentMatchers.eq(roomId),
                org.mockito.ArgumentMatchers.any()
        );
        assertEquals(1L, activationCount(contractA));
        assertEquals(1L, billingSnapshotCount(contractA));
    }
    @Test
    void activationRejectsInsufficientDepositBeforeDispatch() {
        prepareLifecycleFixture();
        jdbcTemplate.update("""
                DELETE FROM contract_deposits
                WHERE contract_id = ?
                """, bytes(contractA));
        assertThrows(
                ContractConflictException.class,
                () -> activationService.activate(contractA)
        );
        assertEquals("DRAFT", lifecycleStatus(contractA));
        assertEquals(0L, activationCount(contractA));
        org.mockito.Mockito.verifyNoInteractions(
                propertyLifecycleClient);
    }
    @Test
    void activationRejectsExistingActiveContractBeforeDispatch() {
        prepareLifecycleFixture();
        mockLifecycleOccupy();
        activationService.activate(contractA);
        assertThrows(
                ContractConflictException.class,
                () -> activationService.activate(contractB)
        );
        assertEquals("ACTIVE", lifecycleStatus(contractA));
        assertEquals("DRAFT", lifecycleStatus(contractB));
        assertEquals(0L, activationCount(contractB));
        org.mockito.Mockito.verify(
                propertyLifecycleClient,
                org.mockito.Mockito.times(1)
        ).occupy(
                org.mockito.ArgumentMatchers.eq(roomId),
                org.mockito.ArgumentMatchers.any()
        );
    }
    // CHECKPOINT_E2_TESTS_END

    // CHECKPOINT_G2_ACTIVATION_TESTS_BEGIN
    @Autowired
    private RentalPropertyActivationRecovery activationRecovery;
    @Test
    void activationRecoveryDoesNotRequireUserAuthentication() {
        prepareLifecycleFixture();
        var original = lifecycle.prepare(contractA);
        org.springframework.security.core.context
                .SecurityContextHolder.clearContext();
        mockLifecycleOccupy();
        activationRecovery.recover(contractA);
        assertEquals("ACTIVE", lifecycleStatus(contractA));
        assertEquals(1L, activationCount(contractA));
        assertEquals(1L, billingSnapshotCount(contractA));
        org.mockito.Mockito.verify(
                propertyLifecycleClient,
                org.mockito.Mockito.times(1)
        ).occupy(roomId, original.request());
    }
    @Test
    void activationRecoveryCannotCreateNewIntent() {
        assertThrows(
                ContractConflictException.class,
                () -> activationRecovery.recover(contractA)
        );
        assertEquals("DRAFT", lifecycleStatus(contractA));
        assertEquals(0L, activationCount(contractA));
        org.mockito.Mockito.verifyNoInteractions(
                propertyLifecycleClient);
    }
    @Test
    void activationRecoveryRejectsChangedContractVersion() {
        prepareLifecycleFixture();
        lifecycle.prepare(contractA);
        jdbcTemplate.update("""
                UPDATE rental_contracts
                SET version = version + 1
                WHERE id = ?
                """,
                bytes(contractA)
        );
        org.springframework.security.core.context
                .SecurityContextHolder.clearContext();
        assertThrows(
                ContractConflictException.class,
                () -> activationRecovery.recover(contractA)
        );
        assertEquals("DRAFT", lifecycleStatus(contractA));
        assertEquals(1L, activationCount(contractA));
        assertEquals(0L, billingSnapshotCount(contractA));
        org.mockito.Mockito.verifyNoInteractions(
                propertyLifecycleClient);
    }
    @Test
    void activationRecoveryReplayDoesNotDuplicateDispatch() {
        prepareLifecycleFixture();
        var original = lifecycle.prepare(contractA);
        org.springframework.security.core.context
                .SecurityContextHolder.clearContext();
        mockLifecycleOccupy();
        activationRecovery.recover(contractA);
        activationRecovery.recover(contractA);
        assertEquals("ACTIVE", lifecycleStatus(contractA));
        assertEquals(1L, billingSnapshotCount(contractA));
        org.mockito.Mockito.verify(
                propertyLifecycleClient,
                org.mockito.Mockito.times(1)
        ).occupy(roomId, original.request());
    }
    // CHECKPOINT_G2_ACTIVATION_TESTS_END

    // CHECKPOINT_G3_ACTIVATION_TESTS_BEGIN
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager recoveryEntityManager;
    @Test
    void activationAckRollbackPreservesPendingIntent() {
        prepareLifecycleFixture();
        var intent = lifecycle.prepare(contractA);
        var ack = occupiedAck(intent);
        var manager = applicationContextForRecovery
                .getBean(
                    org.springframework.transaction
                        .PlatformTransactionManager.class);
        var transaction =
                new org.springframework.transaction.support
                        .TransactionTemplate(manager);
        transaction.setIsolationLevel(
                org.springframework.transaction
                        .TransactionDefinition
                        .ISOLATION_READ_COMMITTED);
        assertThrows(
                IllegalStateException.class,
                () -> transaction.executeWithoutResult(status -> {
                    lifecycle.acknowledge(contractA, ack);
                    recoveryEntityManager.flush();
                    assertEquals(
                            "ACTIVE",
                            lifecycleStatus(contractA));
                    assertEquals(
                            1L,
                            billingSnapshotCount(contractA));
                    throw new IllegalStateException(
                            "Simulated rollback after billing initialization");
                })
        );
        assertEquals("DRAFT", lifecycleStatus(contractA));
        assertEquals(1L, activationCount(contractA));
        assertEquals(0L, billingSnapshotCount(contractA));
        var recovered = lifecycle.prepareRecovery(contractA);
        assertEquals("PENDING", recovered.status());
        assertEquals(intent.request(), recovered.request());
        mockLifecycleOccupy();
        org.springframework.security.core.context
                .SecurityContextHolder.clearContext();
        activationRecovery.recover(contractA);
        assertEquals("ACTIVE", lifecycleStatus(contractA));
        assertEquals(1L, activationCount(contractA));
        assertEquals(1L, billingSnapshotCount(contractA));
        org.mockito.Mockito.verify(
                propertyLifecycleClient,
                org.mockito.Mockito.times(1)
        ).occupy(roomId, intent.request());
    }
    @Autowired
    private org.springframework.context.ApplicationContext
            applicationContextForRecovery;
    @Test
    void concurrentRecoveryKeepsSingleBillingSnapshot()
            throws Exception {
        prepareLifecycleFixture();
        var original = lifecycle.prepare(contractA);
        mockLifecycleOccupy();
        var executor =
                java.util.concurrent.Executors
                        .newFixedThreadPool(2);
        var start =
                new java.util.concurrent.CountDownLatch(1);
        try {
            var first = executor.submit(() -> {
                start.await();
                activationRecovery.recover(contractA);
                return true;
            });
            var second = executor.submit(() -> {
                start.await();
                activationRecovery.recover(contractA);
                return true;
            });
            start.countDown();
            assertTrue(first.get(
                    30,
                    java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(second.get(
                    30,
                    java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(
                    "ACTIVE",
                    lifecycleStatus(contractA));
            assertEquals(
                    1L,
                    activationCount(contractA));
            assertEquals(
                    1L,
                    billingSnapshotCount(contractA));
            org.mockito.Mockito.verify(
                    propertyLifecycleClient,
                    org.mockito.Mockito.atLeastOnce()
            ).occupy(roomId, original.request());
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(
                    30,
                    java.util.concurrent.TimeUnit.SECONDS);
        }
    }
    // CHECKPOINT_G3_ACTIVATION_TESTS_END
}
