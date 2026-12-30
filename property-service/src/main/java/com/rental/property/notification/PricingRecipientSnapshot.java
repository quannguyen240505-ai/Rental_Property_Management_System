package com.rental.property.notification;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Short database transactions only. Caller performs authenticated Rental lookup AFTER claim returns. */
@Repository
public class PricingRecipientSnapshot {
    private static final int MAX_ATTEMPTS = 8;
    private final JdbcTemplate jdbc;
    public PricingRecipientSnapshot(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Claim(UUID intentId, UUID propertyId, Instant occurredAt, String token, int attempt) {}
    private record Intent(UUID policyId, int version, LocalDate date, String reason, Instant occurredAt) {}
    public enum Failure { LOOKUP_ERROR, INVALID_RESPONSE }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public Optional<Claim> claim() {
        var candidates = jdbc.query("""
                SELECT HEX(id) AS intent_id, HEX(property_id) AS property_id, occurred_at, attempts
                FROM pricing_change_outbox
                WHERE status IN ('PENDING_RECIPIENTS','RESOLVING') AND available_at <= UTC_TIMESTAMP(6)
                ORDER BY available_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (row, n) -> new Claim(uuid(row.getString("intent_id")),
                uuid(row.getString("property_id")), row.getObject("occurred_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                UUID.randomUUID().toString(), row.getInt("attempts") + 1));
        if (candidates.isEmpty()) return Optional.empty();
        Claim c = candidates.getFirst();
        if (c.attempt() > MAX_ATTEMPTS) {
            jdbc.update("""
                    UPDATE pricing_change_outbox SET status='RECIPIENTS_FAILED', lease_token=NULL,
                    last_failure='LEASE_EXPIRED' WHERE id=UNHEX(REPLACE(?, '-', ''))
                    """, c.intentId().toString());
            return Optional.empty();
        }
        jdbc.update("""
                UPDATE pricing_change_outbox SET status='RESOLVING', attempts=?, lease_token=?,
                available_at=TIMESTAMPADD(SECOND, 60, UTC_TIMESTAMP(6))
                WHERE id=UNHEX(REPLACE(?, '-', ''))
                """, c.attempt(), c.token(), c.intentId().toString());
        return Optional.of(c);
    }

    /** Only call on successful lookup. Empty list is valid; null or null elements are not. */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public boolean complete(Claim c, List<UUID> recipients) {
        Objects.requireNonNull(c, "claim");
        var distinct = new TreeSet<>(List.copyOf(recipients));
        var matches = jdbc.query("""
                SELECT HEX(policy_id) AS policy_id, policy_version, effective_from, change_reason, occurred_at
                FROM pricing_change_outbox
                WHERE id=UNHEX(REPLACE(?, '-', '')) AND status='RESOLVING' AND lease_token=?
                    AND available_at > UTC_TIMESTAMP(6) FOR UPDATE
                """, (row, n) -> new Intent(uuid(row.getString("policy_id")), row.getInt("policy_version"),
                row.getObject("effective_from", LocalDate.class), row.getString("change_reason"),
                row.getObject("occurred_at", LocalDateTime.class).toInstant(ZoneOffset.UTC)),
                c.intentId().toString(), c.token());
        if (matches.isEmpty()) return false;
        Intent intent = matches.getFirst();
        for (UUID recipient : distinct) {
            UUID eventId = UUID.randomUUID();
            byte[] body = PricingNotificationEnvelope.encode(eventId, recipient, intent.policyId(),
                    intent.version(), intent.date(), intent.reason(), intent.occurredAt());
            jdbc.update("""
                    INSERT INTO pricing_notification_delivery (event_id, intent_id, recipient_user_id, body)
                    VALUES (?, UNHEX(REPLACE(?, '-', '')), UNHEX(REPLACE(?, '-', '')), ?)
                    """, eventId.toString(), c.intentId().toString(), recipient.toString(), body);
        }
        int updated = jdbc.update("""
                UPDATE pricing_change_outbox SET status='RECIPIENTS_RESOLVED', snapshot_at=UTC_TIMESTAMP(6),
                    lease_token=NULL, last_failure=NULL
                WHERE id=UNHEX(REPLACE(?, '-', '')) AND status='RESOLVING' AND lease_token=?
                    AND available_at > UTC_TIMESTAMP(6)
                """, c.intentId().toString(), c.token());
        // Roll back child inserts if the lease expired while materializing the snapshot.
        if (updated != 1) throw new IllegalStateException("Recipient lease expired during snapshot");
        return true;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean retry(Claim c, Failure failure) {
        int delay = Math.min(300, 5 << (c.attempt() - 1));
        return jdbc.update("""
                UPDATE pricing_change_outbox SET status=?, lease_token=NULL, last_failure=?,
                    available_at=TIMESTAMPADD(SECOND, ?, UTC_TIMESTAMP(6))
                WHERE id=UNHEX(REPLACE(?, '-', '')) AND status='RESOLVING' AND lease_token=?
                    AND available_at > UTC_TIMESTAMP(6)
                """, c.attempt() >= MAX_ATTEMPTS ? "RECIPIENTS_FAILED" : "PENDING_RECIPIENTS",
                failure.name(), delay, c.intentId().toString(), c.token()) == 1;
    }

    private static UUID uuid(String hex) {
        return UUID.fromString(hex.replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5"));
    }
}
