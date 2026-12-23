package com.rental.rental.service;

import com.rental.rental.property.PropertyOccupancyHistoryClient.History;
import com.rental.rental.property.PropertyOccupancyHistoryClient.Occupancy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

// Only Rental's MySQL is real. History is a fixture representing a verified Property response.
@SpringBootTest
@ActiveProfiles("integration")
class HistoricalRecipientEvidenceIT {
    private static final Instant OCCUPIED = Instant.parse("2026-12-14T17:00:00.123456Z");
    private static final Instant HANDOVER = Instant.parse("2026-12-14T17:00:10.654321Z");
    private static final Instant RELEASED = HANDOVER.plusSeconds(180);
    private final UUID contract = randomUUID();
    private final UUID profile = randomUUID();
    private final UUID property = randomUUID();
    private final UUID occupancy = randomUUID();
    private final UUID room = randomUUID();
    private final UUID tenant = randomUUID();
    private boolean fixtureStarted;

    @Autowired JdbcTemplate jdbc;
    @Autowired HistoricalRecipientEvidence evidence;

    @BeforeEach
    void seedContract() {
        assertEquals(3307, jdbc.queryForObject("SELECT @@port", Integer.class));
        assertEquals("rental_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
        fixtureStarted = true;
        jdbc.update("""
                INSERT INTO tenant_profiles (id, user_id, full_name)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), 'History fixture tenant')
                """, profile.toString(), tenant.toString());
        jdbc.update("""
                INSERT INTO rental_contracts (id, room_id, tenant_profile_id, status, start_date, end_date,
                    rent_amount, deposit_required, version)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), 'DRAFT', '2026-01-01', '2026-12-31', 0, 0, 0)
                """, contract.toString(), room.toString(), profile.toString());
        jdbc.update("""
                INSERT INTO rental_property_activation_intents (operation_id, contract_id, property_id, room_id,
                    occupancy_id, tenant_user_id, contract_version, status)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?),
                    UUID_TO_BIN(?), UUID_TO_BIN(?), 0, 'PENDING')
                """, randomUUID().toString(), contract.toString(), property.toString(), room.toString(),
                occupancy.toString(), tenant.toString());
    }

    @AfterEach
    void deleteFixture() {
        if (fixtureStarted) {
            jdbc.update("DELETE FROM checkout_settlements WHERE contract_id = UUID_TO_BIN(?)", contract.toString());
            jdbc.update("DELETE FROM rental_property_activation_intents WHERE contract_id = UUID_TO_BIN(?)",
                    contract.toString());
            jdbc.update("DELETE FROM rental_contracts WHERE id = UUID_TO_BIN(?)", contract.toString());
            jdbc.update("DELETE FROM tenant_profiles WHERE id = UUID_TO_BIN(?)", profile.toString());
        }
    }

    @Test
    void readsDurablePropertyEvidenceWhileRentalAckIsPendingWithoutWriting() {
        assertEquals(List.of(tenant), evidence.resolve(history(OCCUPIED, null)));
        assertEquals("PENDING", jdbc.queryForObject("""
                SELECT status FROM rental_property_activation_intents
                WHERE contract_id = UUID_TO_BIN(?) AND acknowledged_at IS NULL
                """, String.class, contract.toString()));
        assertEquals("DRAFT", jdbc.queryForObject("SELECT status FROM rental_contracts WHERE id = UUID_TO_BIN(?)",
                String.class, contract.toString()));
    }

    @Test
    void verifiesPersistedAckAndHandoverAcrossFinanceAndRelease() {
        jdbc.update("UPDATE rental_contracts SET status = 'ACTIVE' WHERE id = UUID_TO_BIN(?)", contract.toString());
        jdbc.update("""
                UPDATE rental_property_activation_intents SET status = 'ACKNOWLEDGED', acknowledged_at = ?
                WHERE contract_id = UUID_TO_BIN(?)
                """, Timestamp.from(OCCUPIED), contract.toString());
        jdbc.update("""
                INSERT INTO checkout_settlements (id, contract_id, checkout_date, handed_over_at)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), '2026-12-15', '2026-12-14 17:00:10.654321')
                """, randomUUID().toString(), contract.toString());

        assertEquals(List.of(tenant), evidence.resolve(history(HANDOVER.minusNanos(1_000), null)));
        assertEquals(List.of(), evidence.resolve(history(HANDOVER, null)));
        jdbc.update("UPDATE rental_contracts SET status = 'ENDED' WHERE id = UUID_TO_BIN(?)", contract.toString());
        assertEquals(List.of(tenant), evidence.resolve(history(OCCUPIED, RELEASED)));
        assertEquals(List.of(), evidence.resolve(history(HANDOVER.plusSeconds(1), RELEASED)));
    }

    @Test
    void conflictingStoredIdentityReturns409() {
        jdbc.update("""
                UPDATE rental_property_activation_intents SET occupancy_id = UUID_TO_BIN(?)
                WHERE contract_id = UUID_TO_BIN(?)
                """, randomUUID().toString(), contract.toString());
        var error = assertThrows(ResponseStatusException.class, () -> evidence.resolve(history(OCCUPIED, null)));
        assertEquals(409, error.getStatusCode().value());
    }

    private History history(Instant occurredAt, Instant releasedAt) {
        return new History(occurredAt, OCCUPIED.minusSeconds(1),
                List.of(new Occupancy(occupancy, contract, property, room, tenant, OCCUPIED, releasedAt)));
    }
}
