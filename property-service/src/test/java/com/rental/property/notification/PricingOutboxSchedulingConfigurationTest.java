package com.rental.property.notification;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class PricingOutboxSchedulingConfigurationTest {
    private final PricingRecipientWorker worker = mock(PricingRecipientWorker.class);
    private final PricingDeliveryOutbox outbox = mock(PricingDeliveryOutbox.class);
    private final PricingNotificationPublisher publisher = mock(PricingNotificationPublisher.class);
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PricingOutboxSchedulingConfiguration.class)
            .withBean(PricingDeliveryOutbox.class, () -> outbox);

    @Test void disabledByDefaultEvenWithDependencies() {
        runner.withBean(PricingRecipientWorker.class, () -> worker)
                .withBean(PricingNotificationPublisher.class, () -> publisher).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(PricingOutboxScheduler.class);
            assertThat(context).doesNotHaveBean(PricingDispatchJob.class);
            assertThat(context).doesNotHaveBean("pricingNotificationTaskScheduler");
            assertThat(context).doesNotHaveBean("org.springframework.context.annotation.internalScheduledAnnotationProcessor");
            verifyNoInteractions(worker, outbox, publisher);
        });
    }

    @Test void enabledWithoutWorkerFailsClosed() {
        runner.withPropertyValues("property.notification.scheduler.enabled=true")
                .withBean(PricingNotificationPublisher.class, () -> publisher)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test void enabledWithoutPublisherFailsClosed() {
        runner.withPropertyValues("property.notification.scheduler.enabled=true")
                .withBean(PricingRecipientWorker.class, () -> worker)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test void enabledSchedulesBothLoopsOnDedicatedPool() {
        var recipientCalled = new CountDownLatch(1);
        var dispatchCalled = new CountDownLatch(1);
        when(worker.resolveOne()).thenAnswer(call -> {
            recipientCalled.countDown();
            return PricingRecipientWorker.Result.NO_WORK;
        });
        when(outbox.claim()).thenAnswer(call -> {
            dispatchCalled.countDown();
            return Optional.empty();
        });
        runner.withPropertyValues("property.notification.scheduler.enabled=true")
                .withBean(PricingRecipientWorker.class, () -> worker)
                .withBean(PricingNotificationPublisher.class, () -> publisher).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(PricingOutboxScheduler.class);
            assertThat(context).hasSingleBean(PricingDispatchJob.class);
            assertThat(context.getBean("pricingNotificationTaskScheduler", ThreadPoolTaskScheduler.class)
                    .getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(2);
            assertTrue(recipientCalled.await(12, TimeUnit.SECONDS), "recipient poll did not run");
            assertTrue(dispatchCalled.await(12, TimeUnit.SECONDS), "dispatch poll did not run");
            verifyNoInteractions(publisher);
        });
    }
}
