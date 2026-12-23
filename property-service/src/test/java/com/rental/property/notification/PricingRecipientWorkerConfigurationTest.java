package com.rental.property.notification;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class PricingRecipientWorkerConfigurationTest {
    private final PricingRecipientSnapshot snapshots = mock(PricingRecipientSnapshot.class);
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertyRecipientLookupConfiguration.class, PricingRecipientWorkerConfiguration.class)
            .withBean(PricingRecipientSnapshot.class, () -> snapshots);

    private ApplicationContextRunner lookupEnabled() {
        return runner.withPropertyValues("property.notification.recipients.enabled=true",
                "property.notification.recipients.auth-base-url=http://127.0.0.1:18081",
                "property.notification.recipients.rental-base-url=http://127.0.0.1:18084",
                "WORKLOAD_PROPERTY_OWNER_LOOKUP_CLIENT_SECRET=qa-owner-only",
                "WORKLOAD_PROPERTY_RENTAL_LOOKUP_CLIENT_SECRET=qa-rental-only");
    }

    @Test void defaultOff() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(PricingRecipientWorker.class);
            verifyNoInteractions(snapshots);
        });
    }

    @Test void workerFlagAloneDoesNotEnableTransportOrWorker() {
        runner.withPropertyValues("property.notification.recipients.worker-enabled=true").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(PricingRecipientWorker.class);
            assertThat(context).doesNotHaveBean(PropertyRecipientLookup.class);
        });
    }

    @Test void transportAloneDoesNotCreateWorker() {
        lookupEnabled().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(PropertyRecipientLookup.class);
            assertThat(context).doesNotHaveBean(PricingRecipientWorker.class);
        });
    }

    @Test void bothFlagsCreateIdleWorkerOnly() {
        lookupEnabled().withPropertyValues("property.notification.recipients.worker-enabled=true").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(PricingRecipientWorker.class);
            assertThat(context).doesNotHaveBean(PricingDispatchJob.class);
            assertThat(context).doesNotHaveBean(PricingNotificationPublisher.class);
            assertThat(context).doesNotHaveBean("org.springframework.context.annotation.internalScheduledAnnotationProcessor");
            verifyNoInteractions(snapshots);
        });
    }
}
