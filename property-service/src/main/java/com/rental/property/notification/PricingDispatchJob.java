package com.rental.property.notification;

/** Deliberately not a Spring bean or scheduled task. Wire only after explicit runtime approval. */
final class PricingDispatchJob {
    private final PricingDeliveryOutbox outbox;
    private final PricingNotificationPublisher publisher;
    PricingDispatchJob(PricingDeliveryOutbox outbox, PricingNotificationPublisher publisher) {
        this.outbox = outbox;
        this.publisher = publisher;
    }
    boolean dispatchOne() {
        var candidate = outbox.claim();
        if (candidate.isEmpty()) return false;
        var claim = candidate.get();
        var outcome = publisher.publish(claim);
        // A false return means a stale lease; do not overwrite the new worker's state.
        if (outcome == PricingNotificationPublisher.Outcome.CONFIRMED) outbox.published(claim);
        else outbox.retry(claim, outcome);
        return true;
    }
}
