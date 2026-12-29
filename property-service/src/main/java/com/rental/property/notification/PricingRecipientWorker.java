package com.rental.property.notification;

import com.rental.property.integration.PropertyWorkloadHttp;
import java.util.List;
import java.util.UUID;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** One bounded attempt. Never hold a database transaction across the remote lookup. */
final class PricingRecipientWorker {
    enum Result { NO_WORK, RESOLVED, FAILURE_RECORDED, LEASE_LOST }

    private final PricingRecipientSnapshot snapshots;
    private final PropertyRecipientLookup lookup;

    PricingRecipientWorker(PricingRecipientSnapshot snapshots, PropertyRecipientLookup lookup) {
        this.snapshots = snapshots;
        this.lookup = lookup;
    }

    Result resolveOne() {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Recipient worker requires a non-transactional caller");
        }
        var candidate = snapshots.claim();
        if (candidate.isEmpty()) return Result.NO_WORK;
        var claim = candidate.get();
        List<UUID> recipients;
        try {
            // Resolve tenants for the original publication, even after a delayed retry.
            // OWNER lookup is intentionally not part of this recipient policy.
            recipients = lookup.tenants(claim.propertyId(), claim.occurredAt());
        } catch (PropertyWorkloadHttp.Failure failure) {
            // On interruption, leave the claim recoverable by lease expiry; do not start more I/O.
            if (Thread.currentThread().isInterrupted()) throw failure;
            var kind = "INVALID_RESPONSE".equals(failure.getMessage())
                    ? PricingRecipientSnapshot.Failure.INVALID_RESPONSE
                    : PricingRecipientSnapshot.Failure.LOOKUP_ERROR;
            return recordFailure(claim, kind);
        }
        // Defense in depth: a malformed list must never become a successful empty snapshot.
        if (recipients == null || recipients.stream().anyMatch(java.util.Objects::isNull)) {
            return recordFailure(claim, PricingRecipientSnapshot.Failure.INVALID_RESPONSE);
        }
        // No retry of partial database writes here. Transaction rollback and lease expiry handle
        // persistence failures. A false result means another worker owns the claim, or it expired.
        return snapshots.complete(claim, List.copyOf(recipients)) ? Result.RESOLVED : Result.LEASE_LOST;
    }

    private Result recordFailure(PricingRecipientSnapshot.Claim claim, PricingRecipientSnapshot.Failure kind) {
        return snapshots.retry(claim, kind) ? Result.FAILURE_RECORDED : Result.LEASE_LOST;
    }
}
