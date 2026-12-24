
package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

import java.nio.ByteBuffer;
import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("integration")
class OccupancyCertificationConcurrencyIT {

    @Autowired
    OccupancyCertificationService certification;

    @Autowired
    ContractOccupancyService occupancyService;

    @Autowired
    JdbcTemplate jdbc;

    @MockitoBean
    RentalContractAccessService access;

    UUID tenantProfileId;
    UUID tenantUserId;
    UUID contractId;
    UUID snapshotId;

    private byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16)
                .putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits())
                .array();
    }

    @BeforeEach
    void setUp() {
        assertEquals("rental_test",
                jdbc.queryForObject(
                        "SELECT DATABASE()", String.class));

        tenantProfileId = UUID.randomUUID();
        tenantUserId = UUID.randomUUID();
        contractId = UUID.randomUUID();
        snapshotId = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO tenant_profiles
                (id, user_id, full_name)
                VALUES (?, ?, ?)
                """,
                bytes(tenantProfileId),
                bytes(tenantUserId),
                "Concurrency Test Tenant");

        jdbc.update("""
                INSERT INTO rental_contracts
                (id, room_id, tenant_profile_id, status,
                 start_date, end_date, rent_amount,
                 deposit_required, version)
                VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?, ?, 0)
                """,
                bytes(contractId),
                bytes(UUID.randomUUID()),
                bytes(tenantProfileId),
                Date.valueOf(LocalDate.of(2026, 1, 1)),
                Date.valueOf(LocalDate.of(2027, 1, 1)),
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
                bytes(snapshotId),
                bytes(contractId),
                2_000_000L,
                Date.valueOf(LocalDate.of(2026, 1, 1)),
                Date.valueOf(LocalDate.of(2026, 2, 1)));

        jdbc.update("""
                INSERT INTO contract_occupancy_intervals
                (id, contract_id, occupant_id, is_primary,
                 occupied_from, occupied_to_exclusive)
                VALUES (?, ?, ?, TRUE, ?, ?)
                """,
                bytes(UUID.randomUUID()),
                bytes(contractId),
                bytes(tenantUserId),
                Date.valueOf(LocalDate.of(2026, 1, 1)),
                Date.valueOf(LocalDate.of(2026, 2, 1)));
    }

    private boolean attemptCertification(
            CountDownLatch start) throws InterruptedException {

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        UUID.randomUUID().toString(),
                        null,
                        List.of(new SimpleGrantedAuthority(
                                "ROLE_OWNER"))
                )
        );

        try {
            start.await();

            certification.certify(
                    contractId,
                    1,
                    true,
                    "Concurrent certification test");

            return true;

        } catch (ResponseStatusException exception) {
            assertEquals(409,
                    exception.getStatusCode().value());
            return false;

        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void concurrentCertificationAllowsExactlyOneSuccess()
            throws Exception {

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        CountDownLatch start = new CountDownLatch(1);

        try {
            Future<Boolean> first = executor.submit(
                    () -> attemptCertification(start));

            Future<Boolean> second = executor.submit(
                    () -> attemptCertification(start));

            start.countDown();

            boolean firstResult =
                    first.get(30, TimeUnit.SECONDS);

            boolean secondResult =
                    second.get(30, TimeUnit.SECONDS);

            assertNotEquals(firstResult, secondResult,
                    "Exactly one certification should succeed");

            Boolean certified = jdbc.queryForObject("""
                    SELECT occupancy_certified
                    FROM billing_period_snapshots
                    WHERE id = ?
                    """,
                    Boolean.class,
                    bytes(snapshotId));

            assertEquals(Boolean.TRUE, certified);

            Integer auditCount = jdbc.queryForObject("""
                    SELECT COUNT(*)
                    FROM billing_period_snapshots
                    WHERE id = ?
                      AND certified_by IS NOT NULL
                      AND certified_at IS NOT NULL
                      AND certification_note IS NOT NULL
                    """,
                    Integer.class,
                    bytes(snapshotId));

            assertEquals(1, auditCount);

        } finally {
            executor.shutdownNow();
        }
    }


    @Test
    void concurrentCertifyAndRecordPreserveCertifiedHistory()
            throws Exception {

        UUID roommateId = UUID.randomUUID();

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        CountDownLatch start = new CountDownLatch(1);

        try {
            Future<Boolean> certifyFuture = executor.submit(
                    () -> attemptCertification(start));

            Future<Boolean> recordFuture = executor.submit(() -> {
                start.await();

                try {
                    // A new co-occupant overlaps January 2026.
                    occupancyService.record(
                            contractId,
                            roommateId,
                            false,
                            LocalDate.of(2026, 1, 10),
                            LocalDate.of(2026, 1, 20));

                    return true;

                } catch (ResponseStatusException exception) {
                    assertEquals(
                            409,
                            exception.getStatusCode().value());
                    return false;
                }
            });

            start.countDown();

            boolean certified =
                    certifyFuture.get(30, TimeUnit.SECONDS);

            boolean recorded =
                    recordFuture.get(30, TimeUnit.SECONDS);

            assertTrue(certified,
                    "Certification must succeed");

            Boolean databaseCertified = jdbc.queryForObject("""
                SELECT occupancy_certified
                FROM billing_period_snapshots
                WHERE id = ?
                """,
                    Boolean.class,
                    bytes(snapshotId));

            assertEquals(Boolean.TRUE, databaseCertified);

            Integer roommateRecords = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM contract_occupancy_intervals
                WHERE contract_id = ?
                  AND occupant_id = ?
                  AND occupied_from = '2026-01-10'
                  AND occupied_to_exclusive = '2026-01-20'
                """,
                    Integer.class,
                    bytes(contractId),
                    bytes(roommateId));

            assertEquals(
                    recorded ? 1 : 0,
                    roommateRecords,
                    "Database must reflect the record result");

        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentCertifyAndClosePreserveCertifiedHistory()
            throws Exception {

        UUID roommateId = UUID.randomUUID();
        UUID roommateIntervalId = UUID.randomUUID();

        // Existing primary tenant remains in the entire period.
        // Add an open-ended co-occupant to test close().
        jdbc.update("""
            INSERT INTO contract_occupancy_intervals
            (id, contract_id, occupant_id, is_primary,
             occupied_from, occupied_to_exclusive)
            VALUES (?, ?, ?, FALSE, ?, NULL)
            """,
                bytes(roommateIntervalId),
                bytes(contractId),
                bytes(roommateId),
                Date.valueOf(LocalDate.of(2026, 1, 10)));

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        CountDownLatch start = new CountDownLatch(1);

        try {
            Future<Boolean> certifyFuture = executor.submit(
                    () -> attemptCertification(start));

            Future<Boolean> closeFuture = executor.submit(() -> {
                start.await();

                try {
                    // Closing on January 20 changes January
                    // occupancy if the period is already certified.
                    occupancyService.close(
                            contractId,
                            roommateIntervalId,
                            LocalDate.of(2026, 1, 20));

                    return true;

                } catch (ResponseStatusException exception) {
                    assertEquals(
                            409,
                            exception.getStatusCode().value());
                    return false;
                }
            });

            start.countDown();

            boolean certified =
                    certifyFuture.get(30, TimeUnit.SECONDS);

            boolean closed =
                    closeFuture.get(30, TimeUnit.SECONDS);

            assertTrue(certified,
                    "Certification must succeed");

            Boolean databaseCertified = jdbc.queryForObject("""
                SELECT occupancy_certified
                FROM billing_period_snapshots
                WHERE id = ?
                """,
                    Boolean.class,
                    bytes(snapshotId));

            assertEquals(Boolean.TRUE, databaseCertified);

            Date actualEnd = jdbc.queryForObject("""
                SELECT occupied_to_exclusive
                FROM contract_occupancy_intervals
                WHERE id = ?
                """,
                    Date.class,
                    bytes(roommateIntervalId));

            if (closed) {
                assertNotNull(actualEnd);
                assertEquals(
                        LocalDate.of(2026, 1, 20),
                        actualEnd.toLocalDate());
            } else {
                assertNull(
                        actualEnd,
                        "Rejected close must leave the interval open");
            }

        } finally {
            executor.shutdownNow();
        }
    }


    @AfterEach
    void cleanUp() {
        if (contractId == null) {
            return;
        }

        jdbc.update("""
                DELETE FROM contract_occupancy_intervals
                WHERE contract_id = ?
                """, bytes(contractId));

        jdbc.update("""
                DELETE FROM billing_period_snapshots
                WHERE contract_id = ?
                """, bytes(contractId));

        jdbc.update("""
                DELETE FROM rental_contracts
                WHERE id = ?
                """, bytes(contractId));

        jdbc.update("""
                DELETE FROM tenant_profiles
                WHERE id = ?
                """, bytes(tenantProfileId));
    }
}
