
package com.rental.billing.service;

import com.rental.billing.dto.RentalMeter;
import com.rental.billing.dto.RentalMeter.Meter;
import com.rental.billing.dto.RentalMeter.Reading;
import com.rental.billing.entity.UtilityType;
import com.rental.billing.repository.UtilityMeterLockRepository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class RentalMeterService {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String READINGS = """
            SELECT r.*, NOT EXISTS (SELECT 1 FROM rental_meter_readings newer WHERE newer.supersedes_id = r.id) AS is_current
            FROM rental_meter_readings r JOIN room_utility_meters m ON m.id = r.meter_id
            WHERE m.room_id = ? AND m.property_id = ?
            """;
    private static final String CURRENT_UNDISPUTED = """
            r.status <> 'DISPUTED'
            AND NOT EXISTS (SELECT 1 FROM rental_meter_readings newer WHERE newer.supersedes_id = r.id)
            """;

    private final JdbcTemplate jdbc;
    private final UtilityMeterLockRepository locks;
    private final MeterPropertyVerifier property;
    private final MeterEvidenceService evidence;

    public RentalMeterService(JdbcTemplate jdbc, UtilityMeterLockRepository locks, MeterPropertyVerifier property,
            MeterEvidenceService evidence) {
        this.jdbc = jdbc;
        this.locks = locks;
        this.property = property;
        this.evidence = evidence;
    }

    @Transactional(readOnly = true)
    public RentalMeter.RoomMeters list(UUID roomId, UUID propertyId, LocalDate boundaryDate, Authentication actor) {
        BillingAccess.staffOperator(actor);
        requireScope(roomId, propertyId);
        List<Reading> readings = boundaryDate == null
                ? jdbc.query(READINGS + " ORDER BY r.measured_at DESC, r.revision DESC, r.id",
                        RentalMeterService::reading, roomId.toString(), propertyId.toString())
                : jdbc.query(READINGS + " AND r.measured_at = ? ORDER BY r.revision DESC, r.id",
                        RentalMeterService::reading, roomId.toString(), propertyId.toString(), utc(boundary(boundaryDate)));
        return new RentalMeter.RoomMeters(meters(roomId, propertyId), readings);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Meter register(RentalMeter.Register request, Authentication actor) {
        BillingAccess.owner(actor);
        requireScope(request.roomId(), request.propertyId());
        validateTime(request.installedAt());
        locks.acquire(request.roomId().toString(), request.utilityType());
        if (!meters(request.roomId(), request.propertyId(), request.utilityType()).isEmpty()) {
            throw conflict("METER_ALREADY_REGISTERED");
        }
        return insertMeter(request.roomId(), request.propertyId(), request.utilityType(),
                request.serialNumber().strip(), request.installedAt());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Reading record(RentalMeter.Measure request, MultipartFile image, Authentication actor) {
        BillingAccess.staffOperator(actor);
        UUID user = UUID.fromString(BillingAccess.user(actor));
        if (request.supersedesId() != null) {
            BillingAccess.owner(actor);
        }
        requireScope(request.roomId(), request.propertyId());
        validateTime(request.measuredAt());
        var meter = meters(request.roomId(), request.propertyId()).stream()
                .filter(candidate -> candidate.id().equals(request.meterId())).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "METER_NOT_FOUND"));
        locks.acquire(request.roomId().toString(), meter.utilityType());

        String digest = evidence.requestDigest(JSON.writeValueAsBytes(request), image);
        var replay = jdbc.query(READINGS + """
                 AND r.meter_id = ? AND r.measured_at = ? AND r.recorded_by = ? AND r.request_digest = ?
                """, RentalMeterService::reading, request.roomId().toString(), request.propertyId().toString(),
                meter.id().toString(), utc(request.measuredAt()), user.toString(), digest).stream().findFirst();
        if (replay.isPresent()) {
            return replay.get();
        }

        var history = meters(request.roomId(), request.propertyId(), meter.utilityType());
        var atTime = jdbc.query(READINGS + " AND r.meter_id = ? AND r.measured_at = ? ORDER BY r.revision DESC LIMIT 1",
                RentalMeterService::reading, request.roomId().toString(), request.propertyId().toString(),
                meter.id().toString(), utc(request.measuredAt())).stream().findFirst().orElse(null);
        UUID replacementId = null;
        int revision = 1;
        String reason = normalized(request.reason());
        String replacementSerial = normalized(request.replacementSerialNumber());
        if (request.supersedesId() != null) {
            if (atTime == null || !atTime.id().equals(request.supersedesId())) {
                throw conflict("READING_REVISION_CHANGED");
            }
            if (reason == null || replacementSerial != null) {
                throw badRequest("CORRECTION_REASON_REQUIRED");
            }
            replacementId = atTime.replacementMeterId();
            revision = atTime.revision() + 1;
        } else {
            if (atTime != null) {
                throw conflict("READING_ALREADY_RECORDED");
            }
            var latest = history.getLast();
            var next = history.stream().filter(candidate -> candidate.installedAt().isAfter(meter.installedAt()))
                    .findFirst().orElse(null);
            if ((history.indexOf(meter) > 0 && request.measuredAt().equals(meter.installedAt()))
                    || request.measuredAt().isBefore(meter.installedAt())
                    || (next != null && !request.measuredAt().isBefore(next.installedAt()))) {
                throw conflict("METER_NOT_ACTIVE_AT_MEASUREMENT");
            }
            if (replacementSerial != null) {
                if (reason == null || request.replacementInitialValue() == null) {
                    throw badRequest("REPLACEMENT_DETAILS_REQUIRED");
                }
                if (!latest.id().equals(meter.id()) || !request.measuredAt().isAfter(meter.installedAt())
                        || history.stream().anyMatch(candidate -> candidate.serialNumber().equalsIgnoreCase(replacementSerial))
                        || hasLaterReadings(meter.id(), request.measuredAt())) {
                    throw conflict("INVALID_METER_REPLACEMENT");
                }
                replacementId = insertMeter(request.roomId(), request.propertyId(), meter.utilityType(),
                        replacementSerial, request.measuredAt()).id();
            }
        }
        if ((replacementId == null) != (request.replacementInitialValue() == null)) {
            throw badRequest("REPLACEMENT_DETAILS_REQUIRED");
        }
        requireContinuousIndex(meter.id(), request.measuredAt(), request.value(),
                replacementId, request.replacementInitialValue());

        UUID id = UUID.randomUUID();
        String evidenceUrl = evidence.store(image);
        jdbc.update("""
                INSERT INTO rental_meter_readings (id, meter_id, replacement_meter_id, measured_at, recorded_at,
                    reading_value, replacement_initial_value, evidence_url, request_digest, recorded_by, revision,
                    supersedes_id, reason, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING')
                """, id.toString(), meter.id().toString(), key(replacementId), utc(request.measuredAt()), utc(now()),
                request.value(), request.replacementInitialValue(), evidenceUrl, digest, user.toString(), revision,
                key(request.supersedesId()), reason);
        return find(request.roomId(), request.propertyId(), id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Reading decide(UUID roomId, UUID propertyId, UUID id, RentalMeter.Decision decision, Authentication actor) {
        String user = BillingAccess.owner(actor);
        requireScope(roomId, propertyId);
        var reading = find(roomId, propertyId, id);
        var meter = meters(roomId, propertyId).stream().filter(item -> item.id().equals(reading.meterId()))
                .findFirst().orElseThrow();
        locks.acquire(roomId.toString(), meter.utilityType());
        var current = find(roomId, propertyId, id);
        if (!current.current()) {
            throw conflict("READING_REVISION_CHANGED");
        }
        switch (decision.action()) {
            case VERIFY -> {
                if (current.status() == RentalMeter.Status.DISPUTED) {
                    throw conflict("DISPUTED_READING_REQUIRES_CORRECTION");
                }
                if (current.status() == RentalMeter.Status.PENDING) {
                    requireContinuousIndex(current.meterId(), current.measuredAt(), current.value(),
                            current.replacementMeterId(), current.replacementInitialValue());
                    evidence.requireStored(current.evidenceUrl());
                    jdbc.update("""
                            UPDATE rental_meter_readings SET status = 'VERIFIED', verified_at = ?, verified_by = ?
                            WHERE id = ?
                            """, utc(now()), user, id.toString());
                }
            }
            case DISPUTE -> {
                String reason = normalized(decision.reason());
                if (reason == null) {
                    throw badRequest("DISPUTE_REASON_REQUIRED");
                }
                if (current.status() != RentalMeter.Status.DISPUTED) {
                    jdbc.update("""
                            UPDATE rental_meter_readings SET status = 'DISPUTED', disputed_at = ?, disputed_by = ?,
                                dispute_reason = ? WHERE id = ?
                            """, utc(now()), user, reason, id.toString());
                }
            }
        }
        return find(roomId, propertyId, id);
    }

    void lockRoom(UUID roomId) {
        for (var type : UtilityType.values()) {
            locks.acquire(roomId.toString(), type);
        }
    }

    List<Meter> meters(UUID roomId, UUID propertyId, UtilityType type) {
        return meters(roomId, propertyId).stream().filter(meter -> meter.utilityType() == type).toList();
    }

    List<Reading> currentBetween(UUID roomId, UUID propertyId, Instant start, Instant end) {
        return jdbc.query(READINGS + """
                 AND r.measured_at BETWEEN ? AND ?
                 AND NOT EXISTS (SELECT 1 FROM rental_meter_readings newer WHERE newer.supersedes_id = r.id)
                """, RentalMeterService::reading, roomId.toString(), propertyId.toString(), utc(start), utc(end));
    }

    private void requireScope(UUID roomId, UUID propertyId) {
        property.verify(roomId.toString(), propertyId.toString());
    }

    private List<Meter> meters(UUID roomId, UUID propertyId) {
        return jdbc.query("""
                SELECT * FROM room_utility_meters WHERE room_id = ? AND property_id = ?
                ORDER BY installed_at, id
                """, (row, index) -> new Meter(id(row, "id"), UtilityType.valueOf(row.getString("utility_type")),
                        row.getString("serial_number"), instant(row, "installed_at")),
                roomId.toString(), propertyId.toString());
    }

    private Meter insertMeter(UUID roomId, UUID propertyId, UtilityType type, String serial, Instant installedAt) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO room_utility_meters (id, property_id, room_id, utility_type, serial_number, installed_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, id.toString(), propertyId.toString(), roomId.toString(), type.name(), serial, utc(installedAt));
        return new Meter(id, type, serial, installedAt);
    }

    private boolean hasLaterReadings(UUID meterId, Instant measuredAt) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM rental_meter_readings WHERE meter_id = ? AND measured_at > ?)
                """, Boolean.class, meterId.toString(), utc(measuredAt)));
    }

    private void requireContinuousIndex(UUID meterId, Instant measuredAt, BigDecimal value,
            UUID replacementId, BigDecimal replacementInitialValue) {
        LocalDateTime timestamp = utc(measuredAt);
        boolean conflicts = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM rental_meter_readings r
                    WHERE ((r.meter_id = ? AND (
                              (r.measured_at < ? AND r.reading_value > ?)
                           OR (r.measured_at > ? AND r.reading_value < ?)))
                       OR (r.replacement_meter_id = ? AND r.replacement_initial_value > ?))
                    AND
                """ + CURRENT_UNDISPUTED + ")", Boolean.class,
                meterId.toString(), timestamp, value, timestamp, value, meterId.toString(), value));
        if (conflicts) throw conflict("METER_INDEX_DECREASED");
        if (replacementId != null && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM rental_meter_readings r
                    WHERE r.meter_id = ? AND r.reading_value < ? AND
                """ + CURRENT_UNDISPUTED + ")", Boolean.class,
                replacementId.toString(), replacementInitialValue))) {
            throw conflict("METER_INDEX_DECREASED");
        }
    }

    private Reading find(UUID roomId, UUID propertyId, UUID id) {
        return jdbc.query(READINGS + " AND r.id = ?", RentalMeterService::reading,
                roomId.toString(), propertyId.toString(), id.toString()).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "READING_NOT_FOUND"));
    }

    private static Reading reading(ResultSet row, int index) throws SQLException {
        return new Reading(id(row, "id"), id(row, "meter_id"), id(row, "replacement_meter_id"),
                instant(row, "measured_at"), instant(row, "recorded_at"), row.getBigDecimal("reading_value"),
                row.getBigDecimal("replacement_initial_value"), row.getString("evidence_url"),
                id(row, "recorded_by"), row.getInt("revision"), id(row, "supersedes_id"), row.getString("reason"),
                RentalMeter.Status.valueOf(row.getString("status")), instant(row, "verified_at"),
                id(row, "verified_by"), instant(row, "disputed_at"), id(row, "disputed_by"),
                row.getString("dispute_reason"), row.getBoolean("is_current"));
    }

    private static UUID id(ResultSet row, String column) throws SQLException {
        String value = row.getString(column);
        return value == null ? null : UUID.fromString(value);
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        var value = row.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static Instant boundary(LocalDate date) {
        return date.atStartOfDay(BUSINESS_ZONE).toInstant();
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    private static void validateTime(Instant value) {
        if (value.isAfter(now()) || value.isBefore(Instant.parse("1000-01-02T00:00:00Z"))
                || !value.equals(value.truncatedTo(ChronoUnit.MILLIS))) {
            throw badRequest("INVALID_MEASURED_AT");
        }
    }

    private static String normalized(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static String key(UUID id) {
        return id == null ? null : id.toString();
    }

    static ResponseStatusException conflict(String code) {
        return new ResponseStatusException(HttpStatus.CONFLICT, code);
    }

    private static ResponseStatusException badRequest(String code) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, code);
    }
}
