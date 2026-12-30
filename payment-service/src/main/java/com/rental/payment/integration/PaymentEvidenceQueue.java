package com.rental.payment.integration;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
class PaymentEvidenceQueue {
    static final int MAX_ATTEMPTS = 8;

    enum Work {
        INBOX("payment_webhook_inbox"), INQUIRY("payment_inquiry_jobs"), OUTBOX("payment_verification_outbox");

        final String table;

        Work(String table) {
            this.table = table;
        }
    }

    record Lease(Work work, String id, String token, int attempt) {}

    private record Candidate(String id, int attempts) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    PaymentEvidenceQueue(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    void atomic(Runnable action) {
        transaction.executeWithoutResult(status -> action.run());
    }

    Optional<Lease> claim(Work work) {
        return transaction.execute(status -> {
            List<Candidate> rows = jdbc.query("""
                    SELECT id, attempt_count FROM %s
                    WHERE (status = 'READY' AND next_retry_at <= CURRENT_TIMESTAMP(6))
                       OR (status = 'PROCESSING' AND lease_until <= CURRENT_TIMESTAMP(6))
                    ORDER BY next_retry_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                    """.formatted(work.table), (row, index) -> new Candidate(row.getString(1), row.getInt(2)));
            if (rows.isEmpty()) return Optional.empty();
            var row = rows.getFirst();
            if (row.attempts() >= MAX_ATTEMPTS) {
                jdbc.update("""
                        UPDATE %s SET status = 'MANUAL', lease_token = NULL, lease_until = NULL,
                            processed_at = CURRENT_TIMESTAMP(6), last_error = 'LEASE_EXHAUSTED'
                        WHERE id = ?
                        """.formatted(work.table), row.id());
                return Optional.empty();
            }
            String token = UUID.randomUUID().toString();
            jdbc.update("""
                    UPDATE %s SET status = 'PROCESSING', attempt_count = attempt_count + 1,
                        last_attempt_at = CURRENT_TIMESTAMP(6), lease_token = ?,
                        lease_until = TIMESTAMPADD(SECOND, 60, CURRENT_TIMESTAMP(6))
                    WHERE id = ?
                    """.formatted(work.table), token, row.id());
            return Optional.of(new Lease(work, row.id(), token, row.attempts() + 1));
        });
    }

    // Call while applying evidence in a transaction. The worker can be superseded after lease expiry.
    boolean lockCurrent(Lease lease) {
        return !jdbc.queryForList("""
                SELECT id FROM %s WHERE id = ? AND status = 'PROCESSING' AND lease_token = ?
                    AND lease_until > CURRENT_TIMESTAMP(6) FOR UPDATE
                """.formatted(lease.work().table), String.class, lease.id(), lease.token()).isEmpty();
    }

    void done(Lease lease) {
        finish(lease, "DONE", null, 0);
    }

    void manual(Lease lease, String reason) {
        finish(lease, "MANUAL", reason, 0);
    }

    void retry(Lease lease, String reason) {
        if (lease.attempt() >= MAX_ATTEMPTS) {
            manual(lease, reason);
        } else {
            long seconds = Math.min(3600, 30L << (lease.attempt() - 1));
            finish(lease, "READY", reason, seconds);
        }
    }

    private void finish(Lease lease, String status, String error, long delay) {
        jdbc.update("""
                UPDATE %s SET status = ?, last_error = ?, lease_token = NULL, lease_until = NULL,
                    processed_at = IF(? = 'READY', NULL, CURRENT_TIMESTAMP(6)),
                    next_retry_at = TIMESTAMPADD(SECOND, ?, CURRENT_TIMESTAMP(6))
                WHERE id = ? AND status = 'PROCESSING' AND lease_token = ?
                """.formatted(lease.work().table), status, error, status, delay, lease.id(), lease.token());
    }
}
