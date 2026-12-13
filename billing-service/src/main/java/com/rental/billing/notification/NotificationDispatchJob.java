package com.rental.billing.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

class NotificationDispatchJob {
    private static final Logger LOG = LoggerFactory.getLogger(NotificationDispatchJob.class);

    private final NotificationOutbox outbox;
    private final NotificationPublisher publisher;

    NotificationDispatchJob(NotificationOutbox outbox, NotificationPublisher publisher) {
        this.outbox = outbox;
        this.publisher = publisher;
    }

    @Scheduled(fixedDelayString = "${billing.notification.poll-delay-ms:1000}")
    @Transactional(propagation = Propagation.NEVER)
    public void dispatch() {
        for (int count = 0; count < 20 && !Thread.currentThread().isInterrupted(); count++) {
            var candidate = outbox.claim();
            if (candidate.isEmpty()) {
                return;
            }
            var claim = candidate.get();
            var outcome = publisher.publish(claim);
            if (outcome == NotificationPublisher.Outcome.INTERRUPTED) {
                return; // The lease makes this row recoverable after shutdown.
            }
            if (outcome == NotificationPublisher.Outcome.CONFIRMED) {
                outbox.published(claim);
            } else {
                outbox.retry(claim, outcome);
                LOG.warn("Billing notification delivery failed eventId={} attempt={} outcome={}",
                        claim.eventId(), claim.attempt(), outcome);
            }
        }
    }
}
