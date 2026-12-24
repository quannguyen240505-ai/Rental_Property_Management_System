package com.rental.property.notification;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Explicit opt-in bean only. Does not start a scheduler, HTTP endpoint, or publisher. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "property.notification.recipients",
        name = {"enabled", "worker-enabled"}, havingValue = "true")
class PricingRecipientWorkerConfiguration {
    @Bean PricingRecipientWorker pricingRecipientWorker(PricingRecipientSnapshot snapshots,
                                                          PropertyRecipientLookup lookup) {
        return new PricingRecipientWorker(snapshots, lookup);
    }
}
