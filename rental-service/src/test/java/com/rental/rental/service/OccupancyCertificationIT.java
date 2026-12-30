
package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.BillingPeriodSnapshot;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.nio.ByteBuffer;
import java.sql.Date;
import java.time.LocalDate;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("integration")
class OccupancyCertificationIT {

    @Autowired
    private OccupancyCertificationService service;

    @Autowired
    private ContractOccupancyService occupancyService;

    @Autowired
    private JdbcTemplate jdbc;

    // Property authorization is tested separately;
    // here we verify real MySQL persistence.
    @MockitoBean
    private RentalContractAccessService access;

    private UUID contractId;
    private UUID tenantProfileId;
    private UUID tenantUserId;
    private UUID ownerId;

    private byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16)
                .putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits())
                .array();
    }

    @BeforeEach
    void setUp() {

        ownerId = UUID.randomUUID();

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        ownerId.toString(),
                        null,
                        List.of(new SimpleGrantedAuthority("ROLE_OWNER"))
                )
        );

        String database = jdbc.queryForObject(
                "SELECT DATABASE()", String.class);

        assertEquals("rental_test", database,
                "Integration test must use rental_test");

        contractId = UUID.randomUUID();
        tenantProfileId = UUID.randomUUID();
        tenantUserId = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO tenant_profiles
                (id, user_id, full_name)
                VALUES (?, ?, ?)
                """,
                bytes(tenantProfileId),
                bytes(tenantUserId),
                "Occupancy Integration Tenant");

        jdbc.update("""
                INSERT INTO rental_contracts
                (id, room_id, tenant_profile_id,
                 status, start_date, end_date,
                 rent_amount, deposit_required, version)
                VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?, ?, 0)
                """,
                bytes(contractId),
                bytes(UUID.randomUUID()),
                bytes(tenantProfileId),
                Date.valueOf(LocalDate.of(2026, 1, 1)),
                Date.valueOf(LocalDate.of(2026, 12, 31)),
                2_000_000L,
                1_000_000L);

        jdbc.update("""
                INSERT INTO billing_period_snapshots
                (id, contract_id, period_number,
                 rent_amount, terms_version,
                 occupancy_certified,
                 period_start, period_end_exclusive)
                VALUES (?, ?, 1, ?, 1, FALSE, ?, ?)
                """,
                bytes(UUID.randomUUID()),
                bytes(contractId),
                2_000_000L,
                Date.valueOf(LocalDate.of(2026, 1, 1)),
                Date.valueOf(LocalDate.of(2026, 2, 1)));
    }

    private void insertOccupant(
            UUID occupantId,
            boolean primary,
            LocalDate from,
            LocalDate toExclusive) {

        jdbc.update("""
                INSERT INTO contract_occupancy_intervals
                (id, contract_id, occupant_id,
                 is_primary, occupied_from,
                 occupied_to_exclusive)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                bytes(UUID.randomUUID()),
                bytes(contractId),
                bytes(occupantId),
                primary,
                Date.valueOf(from),
                toExclusive == null
                        ? null : Date.valueOf(toExclusive));
    }

    private boolean isCertified() {
        Boolean certified = jdbc.queryForObject("""
                SELECT occupancy_certified
                FROM billing_period_snapshots
                WHERE contract_id = ?
                  AND period_number = 1
                """,
                Boolean.class,
                bytes(contractId));

        return Boolean.TRUE.equals(certified);
    }

    @Test
    void certifiesOccupancyAndPersistsToMySQL() {
        insertOccupant(
                tenantUserId,
                true,
                LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 2, 1));

        BillingPeriodSnapshot result =
                service.certify(
                        contractId,
                        1,
                        true,
                        "Verified occupancy records"
                );

        assertTrue(result.getOccupancyCertified());
        assertTrue(isCertified());
    }

    @Test
    void rejectsCertificationWithoutOccupancy() {
        assertThrows(
                ResponseStatusException.class,
                () -> service.certify(
                        contractId,
                        1,
                        true,
                        "Verified occupancy records"
                ));

        assertFalse(isCertified());
    }

    @Test
    void rejectsDuplicateCertification() {
        insertOccupant(
                tenantUserId,
                true,
                LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 2, 1));

        service.certify(
                contractId,
                1,
                true,
                "Verified occupancy records"
        );

        assertThrows(
                ResponseStatusException.class,
                () -> service.certify(
                        contractId,
                        1,
                        true,
                        "Verified occupancy records"
                ));

        assertTrue(isCertified());
    }

    @Test
    void rejectsMissingPrimaryOccupant() {
        insertOccupant(
                UUID.randomUUID(),
                false,
                LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 2, 1));

        assertThrows(
                ResponseStatusException.class,
                () -> service.certify(
                        contractId,
                        1,
                        true,
                        "Verified occupancy records"
                ));

        assertFalse(isCertified());
    }


    @Test
    void rejectsNewOccupancyInsideCertifiedPeriod() {
        insertOccupant(
                tenantUserId,
                true,
                LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 2, 1));

        service.certify(
                contractId,
                1,
                true,
                "Verified occupancy records"
        );

        UUID roommateId = UUID.randomUUID();

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> occupancyService.record(
                        contractId,
                        roommateId,
                        false,
                        LocalDate.of(2026, 1, 15),
                        LocalDate.of(2026, 1, 25))
        );

        assertEquals(
                409,
                error.getStatusCode().value());

        assertTrue(isCertified());
    }

    @Test
    void allowsNewOccupancyAfterCertifiedPeriod() {
        insertOccupant(
                tenantUserId,
                true,
                LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 2, 1));

        service.certify(
                contractId,
                1,
                true,
                "Verified occupancy records"
        );

        UUID roommateId = UUID.randomUUID();

        var saved = occupancyService.record(
                contractId,
                roommateId,
                false,
                LocalDate.of(2026, 2, 1),
                LocalDate.of(2026, 3, 1));

        assertNotNull(saved.getId());
        assertEquals(
                LocalDate.of(2026, 2, 1),
                saved.getOccupiedFrom());

        assertTrue(isCertified());
    }


    @AfterEach
    void cleanUp() {

        SecurityContextHolder.clearContext();

        if (contractId == null || tenantProfileId == null) {
            return;
        }

        jdbc.update("""
                DELETE FROM contract_occupancy_intervals
                WHERE contract_id = ?
                """,
                bytes(contractId));

        jdbc.update("""
                DELETE FROM billing_period_snapshots
                WHERE contract_id = ?
                """,
                bytes(contractId));

        jdbc.update("""
                DELETE FROM rental_contracts
                WHERE id = ?
                """,
                bytes(contractId));

        jdbc.update("""
                DELETE FROM tenant_profiles
                WHERE id = ?
                """,
                bytes(tenantProfileId));
    }
}
