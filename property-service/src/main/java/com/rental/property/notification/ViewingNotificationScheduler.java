package com.rental.property.notification;

import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Opt-in; requires the existing Property publisher, owner lookup and scheduling infrastructure. */
@Component
@ConditionalOnProperty(prefix = "property.notification.viewing", name = "enabled", havingValue = "true")
final class ViewingNotificationScheduler {
    private final ViewingNotificationOutbox outbox;
    private final PropertyRecipientLookup lookup;
    private final PricingNotificationPublisher publisher;
    private final AtomicBoolean running = new AtomicBoolean();

    ViewingNotificationScheduler(ViewingNotificationOutbox outbox, PropertyRecipientLookup lookup,
                                 PricingNotificationPublisher publisher) {
        this.outbox = outbox;
        this.lookup = lookup;
        this.publisher = publisher;
    }

    @Scheduled(scheduler = "pricingNotificationTaskScheduler", initialDelay = 5000, fixedDelay = 5000)
    void tick() {
        if (!running.compareAndSet(false, true)) return;
        try {
            for (int i = 0; i < 3; i++) {
                if (!dispatchOne()) return;
            }
        } finally {
            running.set(false);
        }
    }

    boolean dispatchOne() {
        var pending = outbox.claim();
        if (pending.isEmpty()) return false;
        var c = pending.get();
        String eventId = c.eventId();
        byte[] body = c.body();
        if (body == null) {
            java.util.UUID owner;
            try { owner = lookup.owner(); }
            catch (RuntimeException ex) {
                outbox.retry(c, "OWNER_LOOKUP");
                return true;
            }
            eventId = ViewingNotificationOutbox.eventId(c.viewing(), c.type(), owner).toString();
            body = ViewingNotificationOutbox.encode(c.viewing(), c.type(), owner, c.at(), c.title(), c.message());
            // Persist the resolved recipient and serialized bytes before publication; retries are identical.
            if (!outbox.bindOwner(c, eventId, body)) return true;
        }
        var result = publisher.publish(new PricingDeliveryOutbox.Claim(eventId, body, c.token(), c.attempt()));
        if (result == PricingNotificationPublisher.Outcome.CONFIRMED) outbox.published(c);
        else outbox.retry(c, result.name());
        return true;
    }
}
