package com.rental.property.notification;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Bounded, independent polling loops. Database claims remain the cross-instance fence. */
final class PricingOutboxScheduler {
    static final int BATCH_SIZE = 5;
    private static final Logger LOG = LoggerFactory.getLogger(PricingOutboxScheduler.class);
    private final PricingRecipientWorker recipients;
    private final PricingDispatchJob dispatch;
    private final AtomicBoolean resolving = new AtomicBoolean();
    private final AtomicBoolean publishing = new AtomicBoolean();

    PricingOutboxScheduler(PricingRecipientWorker recipients, PricingDispatchJob dispatch) {
        this.recipients = recipients;
        this.dispatch = dispatch;
    }

    @Scheduled(scheduler = "pricingNotificationTaskScheduler", initialDelay = 5000, fixedDelay = 5000)
    void resolveTick() {
        runBatch(resolving, () -> recipients.resolveOne() != PricingRecipientWorker.Result.NO_WORK, "recipient");
    }

    @Scheduled(scheduler = "pricingNotificationTaskScheduler", initialDelay = 5000, fixedDelay = 5000)
    void dispatchTick() {
        runBatch(publishing, dispatch::dispatchOne, "dispatch");
    }

    private void runBatch(AtomicBoolean running, BooleanSupplier next, String stage) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("Pricing scheduler requires a non-transactional caller");
        }
        if (Thread.currentThread().isInterrupted() || !running.compareAndSet(false, true)) return;
        try {
            for (int i = 0; i < BATCH_SIZE && !Thread.currentThread().isInterrupted(); i++) {
                if (!next.getAsBoolean()) break;
            }
        } catch (RuntimeException failure) {
            // Never log upstream response bodies, credentials or SQL parameter values.
            // A failed transaction or lost lease is recovered by the existing claim/retry machinery.
            LOG.warn("Pricing outbox {} batch stopped; a subsequent poll can recover eligible work", stage);
        } finally {
            running.set(false);
        }
    }
}
