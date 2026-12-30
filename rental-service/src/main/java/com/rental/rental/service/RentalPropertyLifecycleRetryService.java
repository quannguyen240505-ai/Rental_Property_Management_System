package com.rental.rental.service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import static com.rental.rental.service.RentalFinanceOperationStore.bytes;
@Service
public class RentalPropertyLifecycleRetryService {
    private static final Logger log =
            LoggerFactory.getLogger(
                    RentalPropertyLifecycleRetryService.class);
    private static final int MAX_BATCH_SIZE = 20;
    private final JdbcTemplate jdbc;
    private final RentalPropertyActivationRecovery activations;
    private final RentalPropertyReleaseDispatcher releases;
    private final AtomicBoolean running =
            new AtomicBoolean(false);
    private UUID activationCursor;
    private UUID releaseCursor;
    public RentalPropertyLifecycleRetryService(
            JdbcTemplate jdbc,
            RentalPropertyActivationRecovery activations,
            RentalPropertyReleaseDispatcher releases) {
        this.jdbc = jdbc;
        this.activations = activations;
        this.releases = releases;
    }
    public record RetryResult(
            int attempted,
            int successful,
            int failed
    ) {}
    @Transactional(propagation = Propagation.NEVER)
    public RetryResult runOnce(int batchSize) {
        if (batchSize < 1
                || batchSize > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException(
                    "Lifecycle retry batch size must be 1-20");
        }
        if (!running.compareAndSet(false, true)) {
            return new RetryResult(0, 0, 0);
        }
        int attempted = 0;
        int successful = 0;
        int failed = 0;
        try {
            var activationIds =
                    pendingActivations(batchSize);
            for (UUID contractId : activationIds) {
                activationCursor = contractId;
                attempted++;
                try {
                    activations.recover(contractId);
                    successful++;
                } catch (RuntimeException ex) {
                    failed++;
                    log.warn(
                            "Activation recovery failed: contract={}, type={}",
                            contractId,
                            ex.getClass().getSimpleName());
                }
            }
            var releaseIds =
                    pendingReleases(batchSize);
            for (UUID contractId : releaseIds) {
                releaseCursor = contractId;
                attempted++;
                try {
                    releases.dispatch(contractId);
                    successful++;
                } catch (RuntimeException ex) {
                    failed++;
                    log.warn(
                            "Release recovery failed: contract={}, type={}",
                            contractId,
                            ex.getClass().getSimpleName());
                }
            }
            return new RetryResult(
                    attempted,
                    successful,
                    failed);
        } finally {
            running.set(false);
        }
    }
    private List<UUID> pendingActivations(int limit) {
        String sql = """
                SELECT contract_id
                FROM rental_property_activation_intents
                WHERE status = 'PENDING'
                """;
        if (activationCursor != null) {
            var next = jdbc.query(
                    sql + """
                         AND contract_id > ?
                         ORDER BY contract_id
                         LIMIT ?
                         """,
                    (rs, row) ->
                            uuid(rs.getBytes("contract_id")),
                    bytes(activationCursor),
                    limit);
            if (!next.isEmpty()) {
                return next;
            }
            activationCursor = null;
        }
        return jdbc.query(
                sql + """
                     ORDER BY contract_id
                     LIMIT ?
                     """,
                (rs, row) ->
                        uuid(rs.getBytes("contract_id")),
                limit);
    }
    private List<UUID> pendingReleases(int limit) {
        /*
         * Legacy contracts without a verified occupancy
         * identity must not be dispatched automatically.
         */
        String sql = """
                SELECT r.contract_id
                FROM rental_property_release_intents r
                JOIN rental_property_activation_intents a
                  ON a.contract_id = r.contract_id
                 AND a.room_id = r.room_id
                 AND a.status = 'ACKNOWLEDGED'
                WHERE r.status IN (
                    'PENDING',
                    'AWAITING_OCCUPANCY_IDENTITY'
                )
                """;
        if (releaseCursor != null) {
            var next = jdbc.query(
                    sql + """
                         AND r.contract_id > ?
                         ORDER BY r.contract_id
                         LIMIT ?
                         """,
                    (rs, row) ->
                            uuid(rs.getBytes("contract_id")),
                    bytes(releaseCursor),
                    limit);
            if (!next.isEmpty()) {
                return next;
            }
            releaseCursor = null;
        }
        return jdbc.query(
                sql + """
                     ORDER BY r.contract_id
                     LIMIT ?
                     """,
                (rs, row) ->
                        uuid(rs.getBytes("contract_id")),
                limit);
    }
    private static UUID uuid(byte[] data) {
        var buffer = ByteBuffer.wrap(data);
        return new UUID(
                buffer.getLong(),
                buffer.getLong());
    }
}
