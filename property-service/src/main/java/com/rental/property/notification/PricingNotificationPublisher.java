package com.rental.property.notification;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

public class PricingNotificationPublisher {
    static final String EXCHANGE = "rental.events.v1";
    static final String ROUTING_KEY = "notification.created.v1";

    public enum Outcome { CONFIRMED, NACK, TIMEOUT, UNROUTABLE, TRANSPORT_ERROR, INTERRUPTED }

    private final RabbitTemplate rabbit;
    private final Duration confirmTimeout;

    PricingNotificationPublisher(RabbitTemplate rabbit, Duration confirmTimeout) {
        this.rabbit = rabbit;
        this.confirmTimeout = confirmTimeout;
    }

    Outcome publish(PricingDeliveryOutbox.Claim claim) {
        MessageProperties properties = new MessageProperties();
        properties.setMessageId(claim.eventId());
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setContentEncoding("UTF-8");
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        // Delivery attempts use distinct correlations even when the event ID stays the same.
        CorrelationData correlation = new CorrelationData(claim.token());
        try {
            rabbit.send(EXCHANGE, ROUTING_KEY, new Message(claim.body(), properties), correlation);
            var confirm = correlation.getFuture().get(confirmTimeout.toMillis(), TimeUnit.MILLISECONDS);
            // Spring AMQP attaches a returned message before completing the correlated confirm.
            if (correlation.getReturned() != null) {
                return Outcome.UNROUTABLE;
            }
            return confirm.ack() ? Outcome.CONFIRMED : Outcome.NACK;
        } catch (TimeoutException ex) {
            return Outcome.TIMEOUT;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Outcome.INTERRUPTED;
        } catch (AmqpException | ExecutionException ex) {
            return Outcome.TRANSPORT_ERROR;
        }
    }
}
