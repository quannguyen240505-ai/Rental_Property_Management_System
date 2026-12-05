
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

import java.nio.ByteBuffer;
import java.sql.Date;
import java.time.LocalDate;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("integration")
class BillingPeriodCreationIT {

    @Autowired
    private BillingPeriodCreationService service;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private RentalContractAccessService access;

    private UUID contractId;
    private UUID tenantId;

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

        assertEquals("rental_test", database);

        contractId = UUID.randomUUID();
        tenantId = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO tenant_profiles
                (id, full_name)
                VALUES (?, ?)
                """,
                bytes(tenantId),
                "Billing IT Tenant");

        jdbc.update("""
                INSERT INTO rental_contracts
                (id, room_id, tenant_profile_id,
                 status, start_date, end_date,
                 rent_amount, deposit_required, version)
                VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?, ?, 0)
                """,
                bytes(contractId),
                bytes(UUID.randomUUID()),
                bytes(tenantId),
                Date.valueOf(LocalDate.of(2026, 1, 31)),
                Date.valueOf(LocalDate.of(2027, 1, 31)),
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
                Date.valueOf(LocalDate.of(2026, 1, 31)),
                Date.valueOf(LocalDate.of(2026, 2, 28)));
    }

    @Test
    void createsSecondPeriodAndPersistsHistoricalTerms() {
        BillingPeriodSnapshot saved =
                service.createNextPeriod(contractId, 2);

        assertEquals(2, saved.getPeriodNumber());
        assertEquals(
                LocalDate.of(2026, 2, 28),
                saved.getPeriodStart());
        assertEquals(
                LocalDate.of(2026, 3, 31),
                saved.getPeriodEndExclusive());
        assertEquals(2_000_000L, saved.getRentAmount());
        assertEquals(1, saved.getTermsVersion());
        assertFalse(saved.getOccupancyCertified());

        Long persistedRent = jdbc.queryForObject("""
                SELECT rent_amount
                FROM billing_period_snapshots
                WHERE contract_id = ?
                  AND period_number = 2
                """,
                Long.class,
                bytes(contractId));

        assertEquals(2_000_000L, persistedRent);
    }

    @Test
    void rejectsDuplicateSecondPeriod() {
        service.createNextPeriod(contractId, 2);

        assertThrows(
                ResponseStatusException.class,
                () -> service.createNextPeriod(contractId, 2));

        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM billing_period_snapshots
                WHERE contract_id = ?
                  AND period_number = 2
                """,
                Integer.class,
                bytes(contractId));

        assertEquals(1, count);
    }

    @Test
    void rejectsSkippingPreviousBillingPeriod() {
        assertThrows(
                ResponseStatusException.class,
                () -> service.createNextPeriod(contractId, 3));

        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM billing_period_snapshots
                WHERE contract_id = ?
                  AND period_number = 3
                """,
                Integer.class,
                bytes(contractId));

        assertEquals(0, count);
    }

    @AfterEach
    void cleanUp() {
        if (contractId == null || tenantId == null) {
            return;
        }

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
                bytes(tenantId));
    }
}
