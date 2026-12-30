package com.rental.billing.notification;

import java.time.Duration;

import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "billing.notification", name = "enabled", havingValue = "true")
@EnableScheduling
class NotificationPublishingConfiguration {

    @Bean
    CachingConnectionFactory billingNotificationConnectionFactory(
            @Value("${billing.notification.rabbit.host}") String host,
            @Value("${billing.notification.rabbit.port:5672}") int port,
            @Value("${billing.notification.rabbit.username}") String username,
            @Value("${billing.notification.rabbit.password}") String password,
            @Value("${billing.notification.rabbit.virtual-host:/}") String virtualHost) {
        if (host.isBlank() || username.isBlank() || password.isBlank() || virtualHost.isBlank()
                || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Incomplete Billing notification broker configuration");
        }
        var factory = new CachingConnectionFactory(host, port);
        factory.setUsername(username);
        factory.setPassword(password);
        factory.setVirtualHost(virtualHost);
        factory.setConnectionTimeout(5000);
        factory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        factory.setPublisherReturns(true);
        return factory;
    }

    @Bean
    RabbitTemplate billingNotificationRabbitTemplate(CachingConnectionFactory billingNotificationConnectionFactory) {
        var rabbit = new RabbitTemplate(billingNotificationConnectionFactory);
        rabbit.setMandatory(true);
        // Suppress the template's default unmatched-return logging, which can include message data.
        rabbit.setReturnsCallback(returned -> {});
        return rabbit;
    }

    @Bean
    NotificationPublisher billingNotificationPublisher(RabbitTemplate billingNotificationRabbitTemplate) {
        return new NotificationPublisher(billingNotificationRabbitTemplate, Duration.ofSeconds(5));
    }

    @Bean
    NotificationDispatchJob billingNotificationDispatchJob(NotificationOutbox outbox, NotificationPublisher publisher) {
        return new NotificationDispatchJob(outbox, publisher);
    }
}
