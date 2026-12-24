package com.rental.rental.service;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static com.rental.rental.service.RentalFinanceOperationStore.bytes;
import static com.rental.rental.service.TenantRoleVerifier.ReasonCode.*;

@Service
public class TenantRoleVerifier {
    private final JdbcTemplate jdbc;

    public TenantRoleVerifier(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public Verification verify(UUID targetUserId, UUID contractId) {
        // A single consistent InnoDB read covers the contract, tenant and lifecycle evidence.
        // The activation row becomes durable OCCUPY evidence only when ACKNOWLEDGED.
        return jdbc.query("""
                SELECT c.status AS contract_status, c.version,
                       BIN_TO_UUID(t.id) AS profile_id, BIN_TO_UUID(t.user_id) AS profile_user_id,
                       BIN_TO_UUID(a.operation_id) AS activation_id, BIN_TO_UUID(a.occupancy_id) AS occupancy_id,
                       a.status AS activation_status, a.acknowledged_at IS NOT NULL AS has_ack_time,
                       (a.room_id = c.room_id AND a.tenant_user_id = t.user_id AND (a.hold_id <=> c.hold_id)
                           AND a.property_id IS NOT NULL AND a.occupancy_id IS NOT NULL) AS ack_identity_matches,
                       (x.id IS NOT NULL OR x.handed_over_at IS NOT NULL
                           OR EXISTS (SELECT 1 FROM rental_property_release_intents r
                               WHERE r.contract_id = c.id OR r.occupancy_id = a.occupancy_id
                                  OR (r.room_id = c.room_id AND r.status <> 'ACKNOWLEDGED'))
                           OR EXISTS (SELECT 1 FROM rental_contracts other
                               WHERE other.room_id = c.room_id AND other.id <> c.id AND other.status = 'ACTIVE')
                           OR EXISTS (SELECT 1 FROM rental_property_activation_intents other_intent
                               WHERE other_intent.room_id = c.room_id AND other_intent.contract_id <> c.id
                                 AND other_intent.status = 'PENDING')) AS conflicting_lifecycle,
                       UTC_TIMESTAMP(6) AS verified_at
                FROM rental_contracts c
                LEFT JOIN tenant_profiles t ON t.id = c.tenant_profile_id
                LEFT JOIN rental_property_activation_intents a ON a.contract_id = c.id
                LEFT JOIN checkout_settlements x ON x.contract_id = c.id
                WHERE c.id = ?
                """, (ResultSet rows) -> rows.next()
                        ? evaluate(rows, targetUserId, contractId)
                        : Verification.denied(CONTRACT_NOT_FOUND), bytes(contractId));
    }

    private Verification evaluate(ResultSet row, UUID targetUserId, UUID contractId) throws SQLException {
        if (!"ACTIVE".equals(row.getString("contract_status"))) {
            return Verification.denied(CONTRACT_NOT_ACTIVE);
        }
        if (!targetUserId.toString().equals(row.getString("profile_user_id"))) {
            return Verification.denied(TENANT_IDENTITY_MISMATCH);
        }
        String activationId = row.getString("activation_id");
        boolean acknowledged = "ACKNOWLEDGED".equals(row.getString("activation_status"));
        boolean hasAckTime = row.getBoolean("has_ack_time");
        if (row.getBoolean("conflicting_lifecycle")
                || (activationId != null && !row.getBoolean("ack_identity_matches"))
                || (!acknowledged && hasAckTime)) {
            return Verification.denied(OCCUPANCY_EVIDENCE_CONFLICT);
        }
        if (activationId == null || !acknowledged || !hasAckTime) {
            return Verification.denied(ACTIVATION_NOT_CONFIRMED);
        }
        return new Verification(true, targetUserId, contractId, UUID.fromString(row.getString("profile_id")),
                row.getLong("version"), UUID.fromString(activationId), UUID.fromString(row.getString("occupancy_id")),
                row.getObject("verified_at", LocalDateTime.class).toInstant(ZoneOffset.UTC), ELIGIBLE);
    }

    public enum ReasonCode {
        ELIGIBLE, CONTRACT_NOT_FOUND, CONTRACT_NOT_ACTIVE, TENANT_IDENTITY_MISMATCH,
        ACTIVATION_NOT_CONFIRMED, OCCUPANCY_EVIDENCE_CONFLICT
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Verification(boolean eligible, UUID targetUserId, UUID contractId, UUID tenantProfileId,
                               Long contractVersion, UUID activationOperationId, UUID occupancyId,
                               @JsonFormat(shape = JsonFormat.Shape.STRING) Instant verifiedAt, ReasonCode reasonCode) {
        static Verification denied(ReasonCode reason) {
            return new Verification(false, null, null, null, null, null, null, null, reason);
        }
    }
}
