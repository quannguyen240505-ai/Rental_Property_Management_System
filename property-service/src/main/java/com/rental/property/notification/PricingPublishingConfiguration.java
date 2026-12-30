package com.rental.property.notification;

import java.time.Duration;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Opt-in transport only. No scheduled job or recipient resolver is enabled here. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "property.notification.publisher", name = "enabled", havingValue = "true")
class PricingPublishingConfiguration {
    private static final String PREFIX = "property.notification.publisher.";

    @Bean(destroyMethod = "destroy")
    CachingConnectionFactory pricingNotificationConnectionFactory(Environment env) {
        String host = required(env, "host");
        int port = env.getRequiredProperty(PREFIX + "port", Integer.class);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid publisher port");
        String username = required(env, "username");
        String password = required(env, "password");
        String virtualHost = required(env, "virtual-host");
        var factory = new CachingConnectionFactory(host, port);
        factory.setUsername(username);
        factory.setPassword(password);
        factory.setVirtualHost(virtualHost);
        factory.getRabbitConnectionFactory().setConnectionTimeout(5000);
        factory.getRabbitConnectionFactory().setHandshakeTimeout(5000);
        factory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        factory.setPublisherReturns(true);
        return factory;
    }

    @Bean
    RabbitTemplate pricingNotificationRabbitTemplate(
            @Qualifier("pricingNotificationConnectionFactory") CachingConnectionFactory factory) {
        var rabbit = new RabbitTemplate(factory);
        rabbit.setMandatory(true);
        return rabbit;
    }

    @Bean
    PricingNotificationPublisher pricingNotificationPublisher(
            @Qualifier("pricingNotificationRabbitTemplate") RabbitTemplate rabbit) {
        return new PricingNotificationPublisher(rabbit, Duration.ofSeconds(5));
    }

    private static String required(Environment env, String key) {
        String value = env.getRequiredProperty(PREFIX + key);
        if (value.isBlank()) throw new IllegalArgumentException("Blank publisher setting: " + key);
        return value;
    }
}
