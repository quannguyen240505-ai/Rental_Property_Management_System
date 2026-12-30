package com.rental.property.notification;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** The transport and worker gates must also be enabled; missing beans fail startup. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "property.notification.scheduler", name = "enabled", havingValue = "true")
class PricingOutboxSchedulingConfiguration {
    @Bean
    ThreadPoolTaskScheduler pricingNotificationTaskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("pricing-outbox-");
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        scheduler.setAwaitTerminationSeconds(10);
        return scheduler;
    }

    @Bean PricingDispatchJob pricingDispatchJob(PricingDeliveryOutbox outbox, PricingNotificationPublisher publisher) {
        return new PricingDispatchJob(outbox, publisher);
    }

    @Bean PricingOutboxScheduler pricingOutboxScheduler(PricingRecipientWorker recipients, PricingDispatchJob dispatch) {
        return new PricingOutboxScheduler(recipients, dispatch);
    }
}
