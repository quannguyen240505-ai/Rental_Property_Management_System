package com.rental.billing.notification;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class NotificationOutbox {
    static final int MAX_ATTEMPTS = 8;
    static final int LEASE_SECONDS = 60;

    private final JdbcTemplate jdbc;

    public NotificationOutbox(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(BillingNotification event) {
        jdbc.update("""
                INSERT INTO billing_notification_outbox (event_id, body)
                VALUES (?, ?)
                """, event.eventId().toString(), event.encode());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public Optional<Claim> claim() {
        var candidates = jdbc.query("""
                SELECT event_id, body, attempts
                FROM billing_notification_outbox
                WHERE status IN ('READY', 'LEASED') AND available_at <= UTC_TIMESTAMP(6)
                ORDER BY available_at, event_id
                LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (row, index) -> new Claim(row.getString("event_id"), row.getBytes("body"),
                UUID.randomUUID().toString(), row.getInt("attempts") + 1));
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        Claim claim = candidates.getFirst();
        if (claim.attempt() > MAX_ATTEMPTS) {
            jdbc.update("""
                    UPDATE billing_notification_outbox
                    SET status = 'FAILED', lease_token = NULL, last_failure = 'LEASE_EXPIRED'
                    WHERE event_id = ?
                    """, claim.eventId());
            return Optional.empty();
        }
        jdbc.update("""
                UPDATE billing_notification_outbox
                SET status = 'LEASED', attempts = ?, lease_token = ?,
                    available_at = TIMESTAMPADD(SECOND, ?, UTC_TIMESTAMP(6))
                WHERE event_id = ?
                """, claim.attempt(), claim.token(), LEASE_SECONDS, claim.eventId());
        return Optional.of(claim);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean published(Claim claim) {
        return jdbc.update("""
                UPDATE billing_notification_outbox
                SET status = 'PUBLISHED', published_at = UTC_TIMESTAMP(6), lease_token = NULL, last_failure = NULL
                WHERE event_id = ? AND status = 'LEASED' AND lease_token = ?
                    AND available_at > UTC_TIMESTAMP(6)
                """, claim.eventId(), claim.token()) == 1;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean retry(Claim claim, NotificationPublisher.Outcome failure) {
        int delay = Math.min(300, 5 << (claim.attempt() - 1));
        return jdbc.update("""
                UPDATE billing_notification_outbox
                SET status = ?, lease_token = NULL, last_failure = ?,
                    available_at = TIMESTAMPADD(SECOND, ?, UTC_TIMESTAMP(6))
                WHERE event_id = ? AND status = 'LEASED' AND lease_token = ?
                    AND available_at > UTC_TIMESTAMP(6)
                """, claim.attempt() >= MAX_ATTEMPTS ? "FAILED" : "READY", failure.name(),
                delay, claim.eventId(), claim.token()) == 1;
    }

    public record Claim(String eventId, byte[] body, String token, int attempt) {
        public Claim {
            body = body.clone();
        }

        @Override
        public byte[] body() {
            return body.clone();
        }
    }
}
