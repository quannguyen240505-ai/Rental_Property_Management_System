package com.rental.property.notification;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;

class PricingPublishingConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PricingPublishingConfiguration.class);

    @Test void disabledByDefault() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(CachingConnectionFactory.class);
            assertThat(context).doesNotHaveBean(PricingNotificationPublisher.class);
            assertThat(context).doesNotHaveBean(PricingDispatchJob.class);
        });
    }

    @Test void enabledRequiresExplicitConnectionSettings() {
        runner.withPropertyValues("property.notification.publisher.enabled=true")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test void enabledCreatesTransportButNoDispatchOrScheduler() {
        runner.withPropertyValues(
                "property.notification.publisher.enabled=true",
                "property.notification.publisher.host=127.0.0.1",
                "property.notification.publisher.port=5672",
                "property.notification.publisher.username=qa",
                "property.notification.publisher.password=qa-test-only",
                "property.notification.publisher.virtual-host=qa")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(CachingConnectionFactory.class);
                    assertThat(context).hasSingleBean(RabbitTemplate.class);
                    assertThat(context).hasSingleBean(PricingNotificationPublisher.class);
                    assertThat(context).doesNotHaveBean(PricingDispatchJob.class);
                    assertThat(context).doesNotHaveBean("org.springframework.context.annotation.internalScheduledAnnotationProcessor");
                    var factory = context.getBean(CachingConnectionFactory.class);
                    assertThat(factory.getRabbitConnectionFactory().getVirtualHost()).isEqualTo("qa");
                    assertThat(factory.getRabbitConnectionFactory().getConnectionTimeout()).isEqualTo(5000);
                });
    }
}
