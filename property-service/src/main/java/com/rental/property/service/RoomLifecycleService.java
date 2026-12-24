package com.rental.property.service;

import com.rental.property.dto.request.OccupyRoomRequest;
import com.rental.property.dto.request.ReleaseRoomRequest;
import com.rental.property.dto.response.RoomLifecycleAck;
import com.rental.property.entity.*;
import com.rental.property.repository.RoomRepository;
import com.rental.property.repository.RoomHoldRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Property owns the room mutex and durable operation ledger. No cross-service calls in these transactions. */
@Service
public class RoomLifecycleService {
    private final RoomRepository rooms;
    private final RoomHoldRepository holds;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private static final ZoneId HOLD_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    @Autowired
    public RoomLifecycleService(RoomRepository rooms, RoomHoldRepository holds, JdbcTemplate jdbc) {
        this(rooms, holds, jdbc, Clock.systemUTC());
    }
    RoomLifecycleService(RoomRepository rooms, RoomHoldRepository holds, JdbcTemplate jdbc, Clock clock) {
        this.rooms = rooms; this.holds = holds; this.jdbc = jdbc; this.clock = clock;
    }

    private record Command(String type, UUID operationId, UUID contractId, UUID propertyId,
                           UUID roomId, UUID occupancyId, UUID tenantUserId, UUID holdId) {}
    private record Operation(Command command, RoomLifecycleAck ack) {}
    private record Active(UUID occupancyId, UUID contractId, UUID propertyId) {}
    private static String id(UUID value) { return value == null ? null : value.toString(); }
    private static UUID uuid(String value) { return value == null ? null : UUID.fromString(value); }
    private static ResponseStatusException conflict(String code) {
        return new ResponseStatusException(HttpStatus.CONFLICT, code);
    }
    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "LIFECYCLE_ID_REQUIRED");
    }
    private static void validate(Command c) {
        if (c.operationId == null || c.contractId == null || c.propertyId == null
                || c.roomId == null || c.occupancyId == null
                || ("OCCUPY".equals(c.type) && c.tenantUserId == null)) throw invalid();
    }
    private Room lock(Command c) {
        Room room = rooms.findForUpdateById(c.roomId).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "ROOM_NOT_FOUND"));
        if (!c.propertyId.equals(room.getProperty().getId())) throw conflict("PROPERTY_MISMATCH");
        // Serialize new lifecycle writes with coverage reads once a property is attested.
        // A missing row means this property has no certified coverage yet.
        jdbc.query("SELECT property_id FROM property_occupancy_coverage WHERE property_id=UUID_TO_BIN(?) FOR UPDATE",
                (rs, n) -> rs.getBytes(1), id(c.propertyId));
        return room;
    }
    private Optional<RoomLifecycleAck> replay(Command c) {
        List<Operation> found = jdbc.query("""
                SELECT operation_type, operation_id, contract_id, property_id, room_id, occupancy_id,
                       tenant_user_id, hold_id, room_status, applied_at
                FROM room_lifecycle_operations WHERE operation_id=?
                """, (rs, n) -> {
                    Command saved = new Command(rs.getString("operation_type"), uuid(rs.getString("operation_id")),
                            uuid(rs.getString("contract_id")), uuid(rs.getString("property_id")),
                            uuid(rs.getString("room_id")), uuid(rs.getString("occupancy_id")),
                            uuid(rs.getString("tenant_user_id")), uuid(rs.getString("hold_id")));
                    return new Operation(saved, new RoomLifecycleAck(saved.operationId, saved.contractId,
                            saved.propertyId, saved.roomId, saved.occupancyId,
                            RoomStatus.valueOf(rs.getString("room_status")), Instant.parse(rs.getString("applied_at"))));
                }, id(c.operationId));
        if (found.isEmpty()) return Optional.empty();
        Operation previous = found.getFirst();
        if (!previous.command.equals(c)) throw conflict("OPERATION_PAYLOAD_MISMATCH");
        return Optional.of(previous.ack);
    }
    private Optional<Active> active(UUID roomId) {
        return jdbc.query("""
                SELECT occupancy_id, contract_id, property_id FROM room_occupancy_history
                WHERE active_room_id=?
                """, (rs,n) -> new Active(uuid(rs.getString(1)), uuid(rs.getString(2)), uuid(rs.getString(3))),
                id(roomId)).stream().findFirst();
    }
    private boolean usedIdentity(Command c) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM room_occupancy_history
                WHERE occupancy_id=? OR contract_id=? OR (hold_id IS NOT NULL AND hold_id=?)
                """, Long.class, id(c.occupancyId), id(c.contractId), id(c.holdId));
        return count != null && count > 0;
    }
    private RoomLifecycleAck persistAck(Command c, RoomStatus status, Instant now) {
        jdbc.update("""
                INSERT INTO room_lifecycle_operations(operation_id,operation_type,contract_id,property_id,
                room_id,occupancy_id,tenant_user_id,hold_id,room_status,applied_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, id(c.operationId), c.type, id(c.contractId), id(c.propertyId), id(c.roomId),
                id(c.occupancyId), id(c.tenantUserId), id(c.holdId), status.name(), now.toString());
        return new RoomLifecycleAck(c.operationId, c.contractId, c.propertyId, c.roomId, c.occupancyId, status, now);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RoomLifecycleAck occupy(UUID roomId, OccupyRoomRequest request) {
        if (request == null) throw invalid();
        Command c = new Command("OCCUPY", request.operationId(), request.contractId(), request.propertyId(),
                roomId, request.occupancyId(), request.tenantUserId(), request.holdId());
        validate(c);
        // Same room lock as Hold create/approve/close and publication. READ_COMMITTED avoids stale snapshots.
        Room room = lock(c);
        var previous = replay(c); if (previous.isPresent()) return previous.get();
        if (active(roomId).isPresent() || usedIdentity(c)) throw conflict("OCCUPANCY_IDENTITY_ALREADY_USED");
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        List<RoomHold> pending = holds.findByRoom_IdAndStatus(roomId, RoomHoldStatus.PENDING_VERIFICATION);
        List<RoomHold> approved = holds.findByRoom_IdAndStatus(roomId, RoomHoldStatus.APPROVED);
        RoomHold consume = null;
        if (room.getStatus() == RoomStatus.AVAILABLE) {
            if (c.holdId != null || !pending.isEmpty() || !approved.isEmpty()) throw conflict("ACTIVE_HOLD_OR_UNEXPECTED_HOLD");
        } else if (room.getStatus() == RoomStatus.RESERVED) {
            if (c.holdId == null || !pending.isEmpty() || approved.size() != 1
                    || !c.holdId.equals(approved.getFirst().getId())) throw conflict("APPROVED_HOLD_REQUIRED");
            consume = holds.findForUpdate(c.holdId).orElseThrow(() -> conflict("APPROVED_HOLD_REQUIRED"));
            if (consume.getStatus() != RoomHoldStatus.APPROVED
                    || !roomId.equals(consume.getRoom().getId())
                    || !c.propertyId.equals(consume.getRoom().getProperty().getId())
                    || !c.tenantUserId.equals(consume.getCustomerId())
                    || consume.getApprovedBy() == null || consume.getApprovedAt() == null
                    || consume.getExpiresAt() == null
                    || !LocalDateTime.ofInstant(now,HOLD_ZONE).isBefore(consume.getExpiresAt())) {
                throw conflict("HOLD_IDENTITY_OR_EXPIRY_MISMATCH");
            }
        } else { throw conflict("ROOM_NOT_OCCUPIABLE"); }
        try {
            // Unique constraints also protect identity collisions across distinct room locks.
            jdbc.update("""
                    INSERT INTO room_occupancy_history(occupancy_id,contract_id,property_id,room_id,tenant_user_id,hold_id,occupied_at)
                    VALUES (?,?,?,?,?,?,?)
                    """, id(c.occupancyId), id(c.contractId), id(c.propertyId), id(roomId),
                    id(c.tenantUserId), id(c.holdId), now.toString());
            RoomLifecycleAck ack = persistAck(c, RoomStatus.OCCUPIED, now);
            if (consume != null) {
                consume.consume(LocalDateTime.ofInstant(now,HOLD_ZONE));
                holds.saveAndFlush(consume);
            }
            room.setStatus(RoomStatus.OCCUPIED);
            rooms.saveAndFlush(room);
            return ack;
        } catch (DuplicateKeyException ex) {
            // Different room locks may race on a global operation/occupancy/contract ID. Roll back everything.
            throw conflict("LIFECYCLE_IDENTITY_CONFLICT");
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RoomLifecycleAck release(UUID roomId, ReleaseRoomRequest request) {
        if (request == null) throw invalid();
        Command c = new Command("RELEASE", request.operationId(), request.contractId(), request.propertyId(),
                roomId, request.occupancyId(), null, null);
        validate(c);
        Room room = lock(c);
        var previous = replay(c); if (previous.isPresent()) return previous.get();
        Active current = active(roomId).orElseThrow(() -> conflict("ACTIVE_OCCUPANCY_REQUIRED"));
        if (room.getStatus() != RoomStatus.OCCUPIED || !Objects.equals(current.occupancyId,c.occupancyId)
                || !Objects.equals(current.contractId,c.contractId) || !Objects.equals(current.propertyId,c.propertyId))
            throw conflict("OCCUPANCY_IDENTITY_MISMATCH");
        if (!holds.findByRoom_IdAndStatus(roomId, RoomHoldStatus.PENDING_VERIFICATION).isEmpty()
                || !holds.findByRoom_IdAndStatus(roomId, RoomHoldStatus.APPROVED).isEmpty())
            throw conflict("ACTIVE_HOLD_INCONSISTENT");
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        try {
            if (jdbc.update("UPDATE room_occupancy_history SET released_at=? WHERE occupancy_id=? AND released_at IS NULL",
                    now.toString(), id(c.occupancyId)) != 1) throw conflict("OCCUPANCY_ALREADY_RELEASED");
            RoomLifecycleAck ack = persistAck(c, RoomStatus.AVAILABLE, now);
            room.setStatus(RoomStatus.AVAILABLE);
            rooms.saveAndFlush(room);
            return ack;
        } catch (DuplicateKeyException ex) { throw conflict("LIFECYCLE_IDENTITY_CONFLICT"); }
    }
}
