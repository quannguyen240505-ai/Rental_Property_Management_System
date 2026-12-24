package com.rental.property.service;

import com.rental.property.dto.request.OccupyRoomRequest;
import com.rental.property.dto.request.ReleaseRoomRequest;
import com.rental.property.entity.Property;
import com.rental.property.entity.Room;
import com.rental.property.repository.PropertyRepository;
import com.rental.property.repository.RoomRepository;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("mysql-it")
class PropertyOccupancySnapshotMySqlIT {

    @Autowired PropertyRepository properties;
    @Autowired RoomRepository rooms;
    @Autowired PropertyOccupancyHistoryService history;
    @Autowired RoomLifecycleService lifecycle;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;

    @Test
    void coverageLockMakesReadWaitForInFlightLedgerWriteAndSeeCommittedSnapshot()
            throws Exception {

        assertEquals("rental_property_test_db",
                jdbc.queryForObject("SELECT DATABASE()", String.class));

        var property = new Property();
        property.setName("Snapshot QA");
        property.setAddress("QA only");
        property = properties.saveAndFlush(property);

        UUID propertyId = property.getId();

        var room = new Room();
        room.setProperty(property);
        room.setCode("SNAPSHOT");
        room.setTitle("Snapshot QA");
        room.setMonthlyRent(1000000L);
        room.setPublished(true);

        UUID roomId = rooms.saveAndFlush(room).getId();

        Instant from = Instant.now()
                .minus(1, ChronoUnit.DAYS)
                .truncatedTo(ChronoUnit.MICROS);

        jdbc.update("""
                INSERT INTO property_occupancy_coverage
                (property_id,coverage_from,cutover_at,reconciled_at,attestation_id,state)
                VALUES (UUID_TO_BIN(?),?,?,?,?, 'VERIFIED')
                """, propertyId.toString(), from.toString(),
                from.plus(1, ChronoUnit.HOURS).toString(),
                Instant.now().minusSeconds(1).toString(),
                UUID.randomUUID().toString());

        UUID occupancy = UUID.randomUUID();
        UUID contract = UUID.randomUUID();
        UUID tenant = UUID.randomUUID();

        var request = new OccupyRoomRequest(
                UUID.randomUUID(), contract, propertyId,
                occupancy, tenant, null);

        var tx = new TransactionTemplate(txManager);
        tx.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED);

        var applied = new CompletableFuture<Instant>();
        var readerStarted = new CountDownLatch(1);
        var allowCommit = new CountDownLatch(1);

        try (var pool = Executors.newFixedThreadPool(2)) {
            try {
                var writer = pool.submit(() ->
                    tx.executeWithoutResult(status -> {
                        try {
                            var ack = lifecycle.occupy(roomId, request);
                            applied.complete(ack.appliedAt());

                            if (!allowCommit.await(20, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("Commit timeout");
                            }
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(ex);
                        } catch (RuntimeException ex) {
                            applied.completeExceptionally(ex);
                            throw ex;
                        }
                    })
                );

                Instant eventAt = applied.get(10, TimeUnit.SECONDS);

                var reader = pool.submit(() -> {
                    readerStarted.countDown();
                    return history.read(propertyId, eventAt);
                });

                assertTrue(readerStarted.await(5, TimeUnit.SECONDS));

                assertThrows(TimeoutException.class,
                        () -> reader.get(200, TimeUnit.MILLISECONDS));

                allowCommit.countDown();
                writer.get(10, TimeUnit.SECONDS);

                var result = reader.get(10, TimeUnit.SECONDS);

                assertEquals(eventAt, result.occurredAt());
                assertEquals(1, result.candidateOccupancies().size());
                assertEquals(occupancy,
                        result.candidateOccupancies().getFirst().occupancyId());
                assertEquals(tenant,
                        result.candidateOccupancies().getFirst().tenantUserId());

                var release = lifecycle.release(roomId,
                        new ReleaseRoomRequest(UUID.randomUUID(),
                                contract, propertyId, occupancy));

                var retry = history.read(propertyId, eventAt);

                assertEquals(1, retry.candidateOccupancies().size());
                assertEquals(occupancy,
                        retry.candidateOccupancies().getFirst().occupancyId());
                assertEquals(release.appliedAt(),
                        retry.candidateOccupancies().getFirst().releasedAt());

                assertTrue(history.read(propertyId, release.appliedAt())
                        .candidateOccupancies().isEmpty());

            } finally {
                allowCommit.countDown();
            }
        }
    }
}