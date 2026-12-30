package com.rental.property.service;

import com.rental.property.repository.PropertyRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Historical evidence only. Rental decides handover and final tenant recipients. */
@Service
public class PropertyOccupancyHistoryService {
    public record OccupancyRecord(UUID occupancyId, UUID contractId, UUID propertyId, UUID roomId,
            UUID tenantUserId, Instant occupiedAt, Instant releasedAt) { }
    public record Response(UUID propertyId, Instant occurredAt, Instant coverageFrom,
            List<OccupancyRecord> candidateOccupancies) { }
    private record Coverage(String from, String cutover, String reconciled, String attestation, String state) { }
    private record RawOccupancy(String occupancyId, String contractId, String propertyId, String roomId,
            String tenantId, String occupiedAt, String releasedAt) { }
    private record RawOperation(String type, String contractId, String propertyId, String roomId,
            String occupancyId, String tenantId, String roomStatus, String appliedAt) { }

    private final PropertyRepository properties;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    @Autowired
    public PropertyOccupancyHistoryService(PropertyRepository properties, JdbcTemplate jdbc) {
        this(properties, jdbc, Clock.systemUTC());
    }
    PropertyOccupancyHistoryService(PropertyRepository properties, JdbcTemplate jdbc, Clock clock) {
        this.properties = properties; this.jdbc = jdbc; this.clock = clock;
    }

    private static ResponseStatusException incomplete() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "HISTORY_COVERAGE_INCOMPLETE");
    }
    private static Instant parseLedger(String value) {
        if (value == null || !value.endsWith("Z")) throw incomplete();
        try { return Instant.parse(value); }
        catch (RuntimeException ex) { throw incomplete(); }
    }
    private static UUID parseId(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equalsIgnoreCase(value)) throw incomplete();
            return id;
        }
        catch (RuntimeException ex) { throw incomplete(); }
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Response read(UUID propertyId, Instant occurredAt) {
        if (propertyId == null || occurredAt == null || occurredAt.isAfter(clock.instant()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_OCCURRED_AT_UTC");
        try {
            // This must be the FIRST database read in the REPEATABLE_READ transaction.
            // A preceding JPA existsById would establish an older snapshot before the lock.
            // The lock pairs with RoomLifecycleService's write lock.
            List<Coverage> coverages = jdbc.query("""
                    SELECT coverage_from, cutover_at, reconciled_at, attestation_id, state
                    FROM property_occupancy_coverage WHERE property_id=UUID_TO_BIN(?) FOR SHARE
                    """, (rs, row) -> new Coverage(rs.getString(1), rs.getString(2),
                    rs.getString(3), rs.getString(4), rs.getString(5)), propertyId.toString());
            if (!properties.existsById(propertyId))
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "PROPERTY_NOT_FOUND");
            if (coverages.size() != 1) throw incomplete();
            Coverage coverage = coverages.getFirst();
            Instant from = parseLedger(coverage.from());
            Instant cutover = parseLedger(coverage.cutover());
            Instant reconciled = parseLedger(coverage.reconciled());
            if (!"VERIFIED".equals(coverage.state()) || coverage.attestation() == null
                    || coverage.attestation().isBlank() || from.isAfter(cutover)
                    || cutover.isAfter(reconciled) || reconciled.isAfter(clock.instant())
                    || occurredAt.isBefore(from)) throw incomplete();

            List<RawOccupancy> history = jdbc.query("""
                    SELECT occupancy_id, contract_id, property_id, room_id, tenant_user_id,
                           occupied_at, released_at
                    FROM room_occupancy_history WHERE property_id=?
                    """, (rs, row) -> new RawOccupancy(rs.getString(1), rs.getString(2),
                    rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7)),
                    propertyId.toString());
            List<RawOperation> operations = jdbc.query("""
                    SELECT operation_type, contract_id, property_id, room_id, occupancy_id,
                           tenant_user_id, room_status, applied_at
                    FROM room_lifecycle_operations WHERE property_id=?
                    """, (rs, row) -> new RawOperation(rs.getString(1), rs.getString(2),
                    rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
                    rs.getString(7), rs.getString(8)), propertyId.toString());
            Map<UUID, List<RawOperation>> byOccupancy = new HashMap<>();
            for (RawOperation op : operations) {
                UUID id = parseId(op.occupancyId());
                parseLedger(op.appliedAt());
                byOccupancy.computeIfAbsent(id, ignored -> new ArrayList<>()).add(op);
            }
            List<OccupancyRecord> candidates = new ArrayList<>();
            Map<UUID, List<OccupancyRecord>> byRoom = new HashMap<>();
            for (RawOccupancy row : history) {
                UUID id = parseId(row.occupancyId());
                Instant occupied = parseLedger(row.occupiedAt());
                Instant released = row.releasedAt() == null ? null : parseLedger(row.releasedAt());
                if (released != null && released.isBefore(occupied)) throw incomplete();
                if (released != null && released.isBefore(from)) continue;
                if (!propertyId.equals(parseId(row.propertyId()))) throw incomplete();
                UUID contractId = parseId(row.contractId());
                UUID roomId = parseId(row.roomId());
                UUID tenantId = parseId(row.tenantId());
                var ops = byOccupancy.remove(id);
                if (ops == null) throw incomplete();
                int occupies = 0, releases = 0;
                for (RawOperation op : ops) {
                    if (!Objects.equals(row.contractId(), op.contractId())
                            || !Objects.equals(row.propertyId(), op.propertyId())
                            || !Objects.equals(row.roomId(), op.roomId())) throw incomplete();
                    Instant applied = parseLedger(op.appliedAt());
                    if ("OCCUPY".equals(op.type()) && "OCCUPIED".equals(op.roomStatus())
                            && Objects.equals(row.tenantId(), op.tenantId()) && occupied.equals(applied)) occupies++;
                    else if ("RELEASE".equals(op.type()) && "AVAILABLE".equals(op.roomStatus())
                            && op.tenantId() == null && released != null && released.equals(applied)) releases++;
                    else throw incomplete();
                }
                if (occupies != 1 || releases != (released == null ? 0 : 1)) throw incomplete();
                var record = new OccupancyRecord(id, contractId, propertyId,
                        roomId, tenantId, occupied, released);

                if (released == null || released.isAfter(occupied)) {
                    byRoom.computeIfAbsent(roomId, ignored -> new ArrayList<>()).add(record);
                }

                if (!occupied.isAfter(occurredAt)
                        && (released == null || occurredAt.isBefore(released)))
                    candidates.add(record);
            }
            for (var roomHistory : byRoom.values()) {
                roomHistory.sort(Comparator.comparing(OccupancyRecord::occupiedAt));
                OccupancyRecord previous = null;
                for (OccupancyRecord current : roomHistory) {
                    if (previous != null &&
                            (previous.releasedAt() == null ||
                             current.occupiedAt().isBefore(previous.releasedAt()))) {
                        throw incomplete();
                    }
                    previous = current;
                }
            }

            // An operation in the certified interval with no matching occupancy is a gap.
            for (var extra : byOccupancy.values())
                for (RawOperation op : extra)
                    if (!parseLedger(op.appliedAt()).isBefore(from)) throw incomplete();
            return new Response(propertyId, occurredAt, from, List.copyOf(candidates));
        } catch (DataAccessException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "HISTORY_STORE_UNAVAILABLE", ex);
        }
    }
}
