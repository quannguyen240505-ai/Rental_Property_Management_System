package com.rental.rental.service;

import com.rental.rental.service.TenantRoleVerifier.ReasonCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.rental.rental.service.TenantRoleVerifier.ReasonCode.*;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("integration")
@ContextConfiguration(initializers = RentalMySqlTestDataSource.class)
class TenantRoleVerifierIT {
    private final String contract = randomUUID().toString();
    private final String otherContract = randomUUID().toString();
    private final String room = randomUUID().toString();
    private final String property = randomUUID().toString();
    private final String occupancy = randomUUID().toString();
    private final String activationOperation = randomUUID().toString();
    private final String profile = randomUUID().toString();
    private final UUID tenant = randomUUID();

    @Autowired JdbcTemplate jdbc;
    @Autowired TenantRoleVerifier verifier;
    @Autowired PlatformTransactionManager transactionManager;

    @BeforeEach
    void seedAcknowledgedActivation() {
        jdbc.update("""
                INSERT INTO tenant_profiles (id, user_id, full_name)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), 'Role verifier fixture')
                """, profile, tenant.toString());
        seedContract(contract, room, "ACTIVE");
        jdbc.update("""
                INSERT INTO rental_property_activation_intents
                    (operation_id, contract_id, room_id, property_id, occupancy_id, tenant_user_id,
                     contract_version, status, acknowledged_at)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?),
                        UUID_TO_BIN(?), 2, 'ACKNOWLEDGED', '2026-12-10 04:00:00.123456')
                """, activationOperation, contract, room, property, occupancy, tenant.toString());
    }

    @AfterEach
    void removeFixtures() {
        for (String id : List.of(contract, otherContract)) {
            jdbc.update("DELETE FROM rental_property_release_intents WHERE contract_id = UUID_TO_BIN(?)", id);
            jdbc.update("DELETE FROM rental_finance_operations WHERE contract_id = UUID_TO_BIN(?)", id);
            jdbc.update("DELETE FROM checkout_settlements WHERE contract_id = UUID_TO_BIN(?)", id);
            jdbc.update("DELETE FROM rental_property_activation_intents WHERE contract_id = UUID_TO_BIN(?)", id);
            jdbc.update("DELETE FROM rental_contracts WHERE id = UUID_TO_BIN(?)", id);
        }
        jdbc.update("DELETE FROM tenant_profiles WHERE id = UUID_TO_BIN(?)", profile);
    }

    @Test
    void acceptsDurableAckAndReturnsCurrentVersionWithoutMutatingMysql() {
        var read = new TransactionTemplate(transactionManager);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        read.executeWithoutResult(status -> {
            List<Map<String, Object>> before = mutationCounters();
            Instant beforeRead = Instant.now().minusSeconds(5);
            var result = verify();
            assertTrue(result.eligible());
            assertEquals(ELIGIBLE, result.reasonCode());
            assertEquals(tenant, result.targetUserId());
            assertEquals(UUID.fromString(contract), result.contractId());
            assertEquals(UUID.fromString(profile), result.tenantProfileId());
            assertEquals(UUID.fromString(activationOperation), result.activationOperationId());
            assertEquals(UUID.fromString(occupancy), result.occupancyId());
            assertEquals(9L, result.contractVersion());
            assertFalse(result.verifiedAt().isBefore(beforeRead));
            assertFalse(result.verifiedAt().isAfter(Instant.now().plusSeconds(5)));
            assertEquals(before, mutationCounters());
        });
    }

    @Test
    void rejectsMissingInactiveAndWrongTenant() {
        assertEquals(CONTRACT_NOT_FOUND, verifier.verify(tenant, randomUUID()).reasonCode());
        assertEquals(TENANT_IDENTITY_MISMATCH, verifier.verify(randomUUID(), UUID.fromString(contract)).reasonCode());
        jdbc.update("UPDATE tenant_profiles SET user_id = NULL WHERE id = UUID_TO_BIN(?)", profile);
        assertDenied(TENANT_IDENTITY_MISMATCH);
        jdbc.update("UPDATE rental_contracts SET status = 'ENDED' WHERE id = UUID_TO_BIN(?)", contract);
        assertDenied(CONTRACT_NOT_ACTIVE);
    }

    @Test
    void requiresAckStatusAndTimestampAndRejectsInconsistentAck() {
        jdbc.update("UPDATE rental_property_activation_intents SET status = 'PENDING' WHERE contract_id = UUID_TO_BIN(?)",
                contract);
        assertDenied(OCCUPANCY_EVIDENCE_CONFLICT);
        jdbc.update("UPDATE rental_property_activation_intents SET acknowledged_at = NULL WHERE contract_id = UUID_TO_BIN(?)",
                contract);
        assertDenied(ACTIVATION_NOT_CONFIRMED);
        jdbc.update("""
                UPDATE rental_property_activation_intents SET status = 'ACKNOWLEDGED'
                WHERE contract_id = UUID_TO_BIN(?)
                """, contract);
        assertDenied(ACTIVATION_NOT_CONFIRMED);
        jdbc.update("DELETE FROM rental_property_activation_intents WHERE contract_id = UUID_TO_BIN(?)", contract);
        assertDenied(ACTIVATION_NOT_CONFIRMED);
    }

    @Test
    void rejectsAckWithWrongRoomOrTenant() {
        jdbc.update("UPDATE rental_property_activation_intents SET room_id = UUID_TO_BIN(?) WHERE contract_id = UUID_TO_BIN(?)",
                randomUUID().toString(), contract);
        assertDenied(OCCUPANCY_EVIDENCE_CONFLICT);
        jdbc.update("""
                UPDATE rental_property_activation_intents SET room_id = UUID_TO_BIN(?), tenant_user_id = UUID_TO_BIN(?)
                WHERE contract_id = UUID_TO_BIN(?)
                """, room, randomUUID().toString(), contract);
        assertDenied(OCCUPANCY_EVIDENCE_CONFLICT);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsCheckoutWithOrWithoutHandoverTimestamp(boolean handedOver) {
        seedCheckout(handedOver ? "2026-12-12 03:00:00.123456" : null);
        assertDenied(OCCUPANCY_EVIDENCE_CONFLICT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWAITING_OCCUPANCY_IDENTITY", "PENDING", "ACKNOWLEDGED"})
    void rejectsReleaseInAnyStateForTheContract(String status) {
        seedRelease(contract, room, status.equals("AWAITING_OCCUPANCY_IDENTITY") ? null : property,
                status.equals("AWAITING_OCCUPANCY_IDENTITY") ? null : occupancy, status);
        assertDenied(OCCUPANCY_EVIDENCE_CONFLICT);
    }

    @Test
    void rejectsReleaseForSameOccupancyWithWrongPropertyRoomAndContract() {
        String otherRoom = randomUUID().toString();
        seedContract(otherContract, otherRoom, "ENDED");
        seedRelease(otherContract, otherRoom, randomUUID().toString(), occupancy, "ACKNOWLEDGED");
        assertDenied(OCCUPANCY_EVIDENCE_CONFLICT);
    }

    @Test
    void rejectsReleaseForSameContractWithWrongOccupancyAndProperty() {
        seedRelease(contract, room, randomUUID().toString(), randomUUID().toString(), "ACKNOWLEDGED");
        assertDenied(OCCUPANCY_EVIDENCE_CONFLICT);
    }

    @Test
    void acceptsLaterOccupancyAfterHistoricalReleaseAndRejectsAnActiveRoomConflict() {
        seedContract(otherContract, room, "ENDED");
        seedRelease(otherContract, room, property, randomUUID().toString(), "ACKNOWLEDGED");
        assertTrue(verify().eligible());
        jdbc.update("UPDATE rental_contracts SET status = 'ACTIVE' WHERE id = UUID_TO_BIN(?)", otherContract);
        assertDenied(OCCUPANCY_EVIDENCE_CONFLICT);
    }

    @Test
    void readsCommittedSnapshotDuringConcurrentHandoverAndSeesItAfterCommit() {
        try (var executor = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("UPDATE rental_contracts SET version = 10 WHERE id = UUID_TO_BIN(?)", contract);
                seedCheckout("2026-12-12 03:00:00.123456");
                var snapshot = assertDoesNotThrow(() -> executor.submit(this::verify).get(10, TimeUnit.SECONDS));
                assertEquals(ELIGIBLE, snapshot.reasonCode());
                assertEquals(9L, snapshot.contractVersion());
            });
        }
        assertDenied(OCCUPANCY_EVIDENCE_CONFLICT);
    }

    private TenantRoleVerifier.Verification verify() {
        return verifier.verify(tenant, UUID.fromString(contract));
    }

    private void assertDenied(ReasonCode reason) {
        var result = verify();
        assertFalse(result.eligible());
        assertEquals(reason, result.reasonCode());
        assertNull(result.occupancyId());
    }

    private void seedContract(String id, String roomId, String status) {
        jdbc.update("""
                INSERT INTO rental_contracts (id, room_id, tenant_profile_id, status, start_date, end_date,
                    rent_amount, deposit_required, version)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), ?, '2026-01-01', '2026-12-31', 0, 0, 9)
                """, id, roomId, profile, status);
    }

    private void seedCheckout(String handedOverAt) {
        jdbc.update("""
                INSERT INTO checkout_settlements (id, contract_id, checkout_date, handed_over_at)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), '2026-12-12', ?)
                """, randomUUID().toString(), contract, handedOverAt);
    }

    private void seedRelease(String contractId, String roomId, String propertyId, String occupancyId, String status) {
        String operationId = randomUUID().toString();
        jdbc.update("""
                INSERT INTO rental_finance_operations
                    (operation_id, contract_id, settlement_id, ack_id, operation_type, request_hash, ack_payload)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?),
                        'FINANCE_COMPLETION', REPEAT('0', 64), '{"status":"COMPLETED"}')
                """, operationId, contractId, randomUUID().toString(), randomUUID().toString());
        jdbc.update("""
                INSERT INTO rental_property_release_intents
                    (operation_id, contract_id, room_id, finance_operation_id, status, property_id, occupancy_id,
                     acknowledged_at)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), ?,
                        UUID_TO_BIN(?), UUID_TO_BIN(?), ?)
                """, randomUUID().toString(), contractId, roomId, operationId, status, propertyId, occupancyId,
                status.equals("ACKNOWLEDGED") ? "2026-12-12 04:00:00.123456" : null);
    }

    private List<Map<String, Object>> mutationCounters() {
        return jdbc.queryForList("""
                SHOW SESSION STATUS WHERE Variable_name IN ('Com_insert', 'Com_update', 'Com_delete', 'Com_replace')
                """);
    }
}
