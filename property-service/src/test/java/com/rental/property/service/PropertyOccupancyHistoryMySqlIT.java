package com.rental.property.service;

import com.rental.property.entity.Property;
import com.rental.property.repository.PropertyRepository;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("mysql-it")
@Transactional
class PropertyOccupancyHistoryMySqlIT {
    @Autowired PropertyRepository properties;
    @Autowired PropertyOccupancyHistoryService history;
    @Autowired JdbcTemplate jdbc;

    private Instant now() { return Instant.now().truncatedTo(ChronoUnit.MICROS); }
    private Property property() {
        assertEquals("rental_property_test_db", jdbc.queryForObject("SELECT DATABASE()", String.class));
        var p = new Property(); p.setName("History QA"); p.setAddress("QA only");
        return properties.saveAndFlush(p);
    }
    private Instant from() { return now().minus(3, ChronoUnit.DAYS); }
    private void attest(UUID propertyId, Instant from) {
        jdbc.update("""
                INSERT INTO property_occupancy_coverage
                (property_id,coverage_from,cutover_at,reconciled_at,attestation_id,state)
                VALUES (UUID_TO_BIN(?),?,?,?,?, 'VERIFIED')
                """, propertyId.toString(), from.toString(), from.plus(1, ChronoUnit.DAYS).toString(),
                from.plus(2, ChronoUnit.DAYS).toString(), UUID.randomUUID().toString());
    }
    private record Occupancy(UUID id, UUID contract, UUID room, UUID tenant, Instant occupied, Instant released) { }
    private Occupancy add(UUID propertyId, UUID room, UUID tenant, Instant occupied, Instant released,
            boolean occupyAck, boolean releaseAck, UUID ackProperty) {
        var row = new Occupancy(UUID.randomUUID(), UUID.randomUUID(), room, tenant, occupied, released);
        jdbc.update("""
                INSERT INTO room_occupancy_history
                (occupancy_id,contract_id,property_id,room_id,tenant_user_id,occupied_at,released_at)
                VALUES (?,?,?,?,?,?,?)
                """, row.id().toString(), row.contract().toString(), propertyId.toString(),
                room.toString(), tenant.toString(), occupied.toString(), released == null ? null : released.toString());
        if (occupyAck) op("OCCUPY", row, ackProperty, tenant, "OCCUPIED", occupied);
        if (releaseAck && released != null) op("RELEASE", row, ackProperty, null, "AVAILABLE", released);
        return row;
    }
    private void op(String type, Occupancy row, UUID propertyId, UUID tenant, String status, Instant at) {
        jdbc.update("""
                INSERT INTO room_lifecycle_operations
                (operation_id,operation_type,contract_id,property_id,room_id,occupancy_id,tenant_user_id,room_status,applied_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, UUID.randomUUID().toString(), type, row.contract().toString(), propertyId.toString(),
                row.room().toString(), row.id().toString(), tenant == null ? null : tenant.toString(),
                status, at.toString());
    }
    private void conflict(Runnable action) {
        assertEquals(409, assertThrows(ResponseStatusException.class, action::run).getStatusCode().value());
    }

    @Test void twoTenantsSameDayAndMicrosecondHalfOpenBoundaries() {
        UUID p = property().getId(), room = UUID.randomUUID();
        Instant start = now().minus(1, ChronoUnit.DAYS);
        attest(p, from());
        var first = add(p, room, UUID.randomUUID(), start, start.plus(1, ChronoUnit.MICROS), true, true, p);
        var second = add(p, room, UUID.randomUUID(), start.plus(2, ChronoUnit.MICROS), null, true, false, p);
        assertEquals(first.id(), history.read(p, start).candidateOccupancies().getFirst().occupancyId());
        assertTrue(history.read(p, start.plus(1, ChronoUnit.MICROS)).candidateOccupancies().isEmpty());
        assertEquals(second.id(), history.read(p, start.plus(2, ChronoUnit.MICROS))
                .candidateOccupancies().getFirst().occupancyId());
        assertEquals(1, history.read(p, start.plus(3, ChronoUnit.MICROS)).candidateOccupancies().size());
    }

    @Test void releaseAtCoverageBoundaryReturnsEmpty() {
        UUID p = property().getId();
        Instant boundary = from();
        attest(p, boundary);

        add(p, UUID.randomUUID(), UUID.randomUUID(),
                boundary.minus(1, ChronoUnit.DAYS),
                boundary, true, true, p);

        var result = history.read(p, boundary);

        assertEquals(boundary, result.coverageFrom());
        assertEquals(boundary, result.occurredAt());
        assertTrue(result.candidateOccupancies().isEmpty());
    }

    @Test void missingReleaseAckAtCoverageBoundaryFailsClosed() {
        UUID p = property().getId();
        Instant boundary = from();
        attest(p, boundary);

        add(p, UUID.randomUUID(), UUID.randomUUID(),
                boundary.minus(1, ChronoUnit.DAYS),
                boundary, true, false, p);

        conflict(() -> history.read(p, boundary));
    }

    @Test void orphanReleaseAtCoverageBoundaryFailsClosed() {
        UUID p = property().getId();
        Instant boundary = from();
        attest(p, boundary);

        var row = add(p, UUID.randomUUID(), UUID.randomUUID(),
                boundary.minus(1, ChronoUnit.DAYS),
                boundary, true, true, p);

        jdbc.update(
                "UPDATE room_occupancy_history SET property_id=? WHERE occupancy_id=?",
                UUID.randomUUID().toString(), row.id().toString());

        conflict(() -> history.read(p, boundary));
    }

    @Test void overlappingOccupanciesInSameRoomFailClosed() {
        UUID p = property().getId(), room = UUID.randomUUID();
        Instant start = now().minus(1, ChronoUnit.DAYS);
        attest(p, from());

        add(p, room, UUID.randomUUID(), start,
                start.plusSeconds(60), true, true, p);

        add(p, room, UUID.randomUUID(), start.plusSeconds(30),
                null, true, false, p);

        conflict(() -> history.read(p, start.plusSeconds(40)));
    }

    @Test void databaseRejectsTwoOpenOccupanciesInSameRoom() {
        UUID p = property().getId(), room = UUID.randomUUID();
        Instant start = now().minus(1, ChronoUnit.DAYS);
        attest(p, from());

        add(p, room, UUID.randomUUID(), start,
                null, true, false, p);

        assertThrows(org.springframework.dao.DuplicateKeyException.class,
                () -> add(p, room, UUID.randomUUID(), start.plusSeconds(1),
                        null, true, false, p));
    }

    @Test void adjacentOccupanciesInSameRoomAreValid() {
        UUID p = property().getId(), room = UUID.randomUUID();
        Instant start = now().minus(1, ChronoUnit.DAYS);
        Instant boundary = start.plusSeconds(60);
        attest(p, from());

        var first = add(p, room, UUID.randomUUID(), start,
                boundary, true, true, p);

        var second = add(p, room, UUID.randomUUID(), boundary,
                null, true, false, p);

        var before = history.read(p, boundary.minus(1, ChronoUnit.MICROS));
        assertEquals(1, before.candidateOccupancies().size());
        assertEquals(first.id(),
                before.candidateOccupancies().getFirst().occupancyId());

        var after = history.read(p, boundary);
        assertEquals(1, after.candidateOccupancies().size());
        assertEquals(second.id(),
                after.candidateOccupancies().getFirst().occupancyId());
    }

    @Test void simultaneousOccupanciesInDifferentRoomsAreValid() {
        UUID p = property().getId();
        Instant start = now().minus(1, ChronoUnit.DAYS);
        attest(p, from());

        add(p, UUID.randomUUID(), UUID.randomUUID(), start,
                null, true, false, p);

        add(p, UUID.randomUUID(), UUID.randomUUID(), start,
                null, true, false, p);

        assertEquals(2,
                history.read(p, start).candidateOccupancies().size());
    }

    @Test void nonCanonicalLedgerUuidFailsClosed() {
        UUID p = property().getId();
        Instant start = now().minus(1, ChronoUnit.DAYS);
        attest(p, from());

        var row = add(p, UUID.randomUUID(), UUID.randomUUID(),
                start, null, true, false, p);

        jdbc.update("""
                UPDATE room_occupancy_history
                SET contract_id=?
                WHERE occupancy_id=?
                """, "1-1-1-1-1", row.id().toString());

        jdbc.update("""
                UPDATE room_lifecycle_operations
                SET contract_id=?
                WHERE occupancy_id=?
                """, "1-1-1-1-1", row.id().toString());

        conflict(() -> history.read(p, start));
    }

    @Test void historicalOverlapOutsideQueryInstantFailsClosed() {
        UUID p = property().getId(), room = UUID.randomUUID();
        Instant start = now().minus(1, ChronoUnit.DAYS);
        attest(p, from());

        add(p, room, UUID.randomUUID(), start,
                start.plusSeconds(60), true, true, p);

        add(p, room, UUID.randomUUID(), start.plusSeconds(30),
                start.plusSeconds(90), true, true, p);

        conflict(() -> history.read(p, start.plusSeconds(120)));
    }

    @Test void beforeCoverageBoundaryFailsClosed() {
        UUID p = property().getId();
        Instant boundary = from();
        attest(p, boundary);

        conflict(() -> history.read(
                p, boundary.minus(1, ChronoUnit.MICROS)));

        assertTrue(history.read(p, boundary)
                .candidateOccupancies().isEmpty());
    }

    @Test void revokedCoverageFailsClosed() {
        UUID p = property().getId();
        Instant boundary = from();
        attest(p, boundary);

        jdbc.update(
                "UPDATE property_occupancy_coverage SET state='REVOKED' WHERE property_id=UUID_TO_BIN(?)",
                p.toString());

        conflict(() -> history.read(p, boundary));
    }

    @Test void noAttestationFailsClosedEvenWithValidPropertyLedger() {
        UUID p = property().getId(); Instant at = now().minus(1, ChronoUnit.DAYS);
        add(p, UUID.randomUUID(), UUID.randomUUID(), at, null, true, false, p);
        conflict(() -> history.read(p, at)); // Includes missing Rental ACK / legacy reconciliation case.
    }

    @Test void missingOccupyAckAndMismatchedPropertyFailClosed() {
        UUID p = property().getId(); Instant at = now().minus(1, ChronoUnit.DAYS);
        attest(p, from());
        add(p, UUID.randomUUID(), UUID.randomUUID(), at, null, false, false, p);
        conflict(() -> history.read(p, at));
    }

    @Test void wrongAckPropertyAndInvalidLedgerTimeFailClosed() {
        UUID p = property().getId(); Instant at = now().minus(1, ChronoUnit.DAYS);
        attest(p, from());
        var row = add(p, UUID.randomUUID(), UUID.randomUUID(), at, null, true, false, UUID.randomUUID());
        conflict(() -> history.read(p, at));
        jdbc.update("UPDATE room_lifecycle_operations SET property_id=? WHERE occupancy_id=?",
                p.toString(), row.id().toString());
        jdbc.update("UPDATE room_occupancy_history SET occupied_at='not-an-instant' WHERE occupancy_id=?",
                row.id().toString());
        conflict(() -> history.read(p, at));
    }

    @Test void verifiedEmptyPropertyReturnsEmptyAndMissingPropertyIs404() {
        UUID p = property().getId(); attest(p, from());
        var result = history.read(p, now().minus(1, ChronoUnit.DAYS));
        assertEquals(p, result.propertyId());
        assertTrue(result.candidateOccupancies().isEmpty());
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> history.read(UUID.randomUUID(), now().minus(1, ChronoUnit.DAYS)))
                .getStatusCode().value());
    }

    @Test void historyDoesNotDependOnCurrentRoomMembershipOrPublication() {
        UUID p = property().getId(); Instant at = now().minus(1, ChronoUnit.DAYS);
        attest(p, from());
        UUID historicalRoomNoLongerInCurrentMembership = UUID.randomUUID();
        var row = add(p, historicalRoomNoLongerInCurrentMembership, UUID.randomUUID(), at, null, true, false, p);
        assertEquals(row.id(), history.read(p, at).candidateOccupancies().getFirst().occupancyId());
    }
}
