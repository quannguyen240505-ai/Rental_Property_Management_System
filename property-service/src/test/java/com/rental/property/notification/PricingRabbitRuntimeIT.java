package com.rental.property.notification;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.core.env.StandardEnvironment;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit opt-in: mvn -pl property-service -Dtest=PricingRabbitRuntimeIT test.
 * Requires a new, dedicated empty QA vhost; never use a shared application vhost. */
class PricingRabbitRuntimeIT {
    @Test void mandatoryReturnThenConfirmedRetryWithSameEvent() {
        var env = new StandardEnvironment();
        String prefix = "property.notification.publisher.";
        assertEquals("127.0.0.1", env.getRequiredProperty(prefix + "host"));
        assertEquals("thien_pricing_publisher_qa_20261209", env.getRequiredProperty(prefix + "virtual-host"));
        var config = new PricingPublishingConfiguration();
        CachingConnectionFactory factory = config.pricingNotificationConnectionFactory(env);
        try {
            RabbitTemplate rabbit = config.pricingNotificationRabbitTemplate(factory);
            var publisher = config.pricingNotificationPublisher(rabbit);
            var admin = new RabbitAdmin(factory);
            var exchange = new TopicExchange(PricingNotificationPublisher.EXCHANGE, true, false);
            admin.declareExchange(exchange);
            var event = UUID.randomUUID();
            var body = PricingNotificationEnvelope.encode(event, UUID.randomUUID(), UUID.randomUUID(), 2,
                    LocalDate.of(2099, 2, 1), "QA only", Instant.now());
            var first = new PricingDeliveryOutbox.Claim(event.toString(), body, UUID.randomUUID().toString(), 1);
            assertEquals(PricingNotificationPublisher.Outcome.UNROUTABLE, publisher.publish(first));
            var queue = new Queue("pricing.publisher.qa." + UUID.randomUUID(), true, false, false);
            admin.declareQueue(queue);
            try {
                admin.declareBinding(BindingBuilder.bind(queue).to(exchange).with(PricingNotificationPublisher.ROUTING_KEY));
                var retry = new PricingDeliveryOutbox.Claim(event.toString(), body, UUID.randomUUID().toString(), 2);
                assertEquals(PricingNotificationPublisher.Outcome.CONFIRMED, publisher.publish(retry));
                var received = rabbit.receive(queue.getName(), 5000);
                assertNotNull(received);
                assertArrayEquals(body, received.getBody());
                assertEquals(event.toString(), received.getMessageProperties().getMessageId());
                assertEquals("application/json", received.getMessageProperties().getContentType());
                assertEquals(org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT,
                        received.getMessageProperties().getReceivedDeliveryMode());
                assertNull(rabbit.receive(queue.getName(), 200));
            } finally {
                admin.deleteQueue(queue.getName());
            }
        } finally {
            factory.destroy();
        }
    }
}
