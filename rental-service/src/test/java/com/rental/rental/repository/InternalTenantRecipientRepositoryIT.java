
package com.rental.rental.repository;

import com.rental.rental.entity.ContractStatus;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.nio.ByteBuffer;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("integration")
class InternalTenantRecipientRepositoryIT {

    @Autowired
    private RentalContractRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    private final List<UUID> contractIds = new ArrayList<>();
    private final List<UUID> profileIds = new ArrayList<>();

    private final LocalDate asOf =
            LocalDate.of(2026, 12, 15);

    private byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16)
                .putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits())
                .array();
    }

    @BeforeEach
    void setUp() {
        String database = jdbc.queryForObject(
                "SELECT DATABASE()", String.class);

        assertEquals("rental_test", database,
                "Must run against rental_test only");
    }

    private UUID createProfile(UUID userId) {
        UUID profileId = UUID.randomUUID();
        profileIds.add(profileId);

        jdbc.update("""
            INSERT INTO tenant_profiles
                (id, user_id, full_name)
            VALUES (?, ?, ?)
            """,
                bytes(profileId),
                userId == null ? null : bytes(userId),
                "Recipient Integration Tenant"
        );

        return profileId;
    }

    private void createContract(
            UUID roomId,
            UUID profileId,
            String status,
            LocalDate start,
            LocalDate end) {

        UUID contractId = UUID.randomUUID();
        contractIds.add(contractId);

        jdbc.update("""
            INSERT INTO rental_contracts
                (id, room_id, tenant_profile_id,
                 status, start_date, end_date,
                 rent_amount, deposit_required, version)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0)
            """,
                bytes(contractId),
                bytes(roomId),
                bytes(profileId),
                status,
                Date.valueOf(start),
                Date.valueOf(end),
                2_000_000L,
                500_000L
        );
    }

    @Test
    void filtersByRoomStatusDatesAndDistinctUserId() {
        UUID roomA = UUID.randomUUID();
        UUID roomB = UUID.randomUUID();
        UUID outsideRoom = UUID.randomUUID();

        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();

        UUID profileA = createProfile(userA);
        UUID profileB = createProfile(userB);
        UUID profileNull = createProfile(null);

        // Included: starts exactly on asOf.
        createContract(
                roomA, profileA, "ACTIVE",
                asOf, asOf.plusMonths(1));

        // Included: same user, different room.
        createContract(
                roomB, profileA, "ACTIVE",
                asOf.minusDays(10), asOf.plusDays(10));

        // Included: a second user.
        createContract(
                roomB, profileB, "ACTIVE",
                asOf.minusDays(1), asOf.plusDays(1));

        // Excluded: room outside requested property.
        createContract(
                outsideRoom, profileB, "ACTIVE",
                asOf.minusDays(1), asOf.plusDays(1));

        // Excluded: contract starts tomorrow.
        createContract(
                roomA, profileB, "ACTIVE",
                asOf.plusDays(1), asOf.plusMonths(1));

        // Excluded: endDate is exclusive.
        createContract(
                roomA, profileB, "ACTIVE",
                asOf.minusMonths(1), asOf);

        // Excluded: not ACTIVE.
        for (String status : List.of(
                "DRAFT", "ENDED", "CANCELLED")) {
            createContract(
                    roomA, profileB, status,
                    asOf.minusDays(1), asOf.plusDays(1));
        }

        // Excluded: tenant has no Auth User UUID.
        createContract(
                roomA, profileNull, "ACTIVE",
                asOf.minusDays(1), asOf.plusDays(1));

        List<UUID> result =
                repository.findDistinctTenantUserIds(
                        List.of(roomA, roomB),
                        ContractStatus.ACTIVE,
                        asOf);

        assertEquals(2, result.size());
        assertEquals(
                java.util.Set.of(userA, userB),
                java.util.Set.copyOf(result));
    }

    @AfterEach
    void cleanUp() {
        // Delete children before parent profiles.
        for (UUID contractId : contractIds) {
            jdbc.update(
                    "DELETE FROM rental_contracts WHERE id = ?",
                    bytes(contractId));
        }

        for (UUID profileId : profileIds) {
            jdbc.update(
                    "DELETE FROM tenant_profiles WHERE id = ?",
                    bytes(profileId));
        }
    }
}
