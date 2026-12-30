package com.rental.property.notification;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PricingNotificationPublisherTest {
    @Test void envelopeMatchesConsumerV1() {
        var event = UUID.randomUUID(); var tenant = UUID.randomUUID(); var policy = UUID.randomUUID();
        var instant = Instant.parse("2026-12-09T04:00:00Z");
        var body = PricingNotificationEnvelope.encode(event, tenant, policy, 2,
                LocalDate.parse("2027-01-01"), "Tăng giá \"điện\"", instant);
        var json = JsonMapper.builder().build().readTree(body);
        assertEquals(1, json.get("schemaVersion").asInt());
        assertEquals(event.toString(), json.get("eventId").asText());
        assertEquals(tenant.toString(), json.get("recipientUserId").asText());
        assertEquals(policy.toString(), json.get("entityId").asText());
        assertEquals(instant.toString(), json.get("occurredAt").asText());
        assertEquals("PRICING_POLICY_CHANGED", json.get("eventType").asText());
        assertTrue(json.get("payload").get("message").asText().contains("2027-01-01"));
        assertTrue(json.get("payload").get("message").asText().contains("Tăng giá \"điện\""));
    }
    @Test void confirms() { dispatch(PricingNotificationPublisher.Outcome.CONFIRMED); }
    @Test void nack() { dispatch(PricingNotificationPublisher.Outcome.NACK); }
    @Test void timeout() { dispatch(PricingNotificationPublisher.Outcome.TIMEOUT); }
    @Test void returnedEvenWithAck() { dispatch(PricingNotificationPublisher.Outcome.UNROUTABLE); }
    @Test void transportFailure() { dispatch(PricingNotificationPublisher.Outcome.TRANSPORT_ERROR); }

    private void dispatch(PricingNotificationPublisher.Outcome result) {
        var rabbit = mock(RabbitTemplate.class); var outbox = mock(PricingDeliveryOutbox.class);
        var claim = new PricingDeliveryOutbox.Claim(UUID.randomUUID().toString(), new byte[]{1,2},
                UUID.randomUUID().toString(), 1);
        when(outbox.claim()).thenReturn(Optional.of(claim));
        doAnswer(call -> {
            Message m = call.getArgument(2); CorrelationData c = call.getArgument(3);
            assertArrayEquals(claim.body(), m.getBody());
            assertEquals(claim.eventId(), m.getMessageProperties().getMessageId());
            assertEquals(MessageDeliveryMode.PERSISTENT, m.getMessageProperties().getDeliveryMode());
            assertEquals("application/json", m.getMessageProperties().getContentType());
            assertEquals(claim.token(), c.getId());
            if (result == PricingNotificationPublisher.Outcome.TRANSPORT_ERROR)
                throw new AmqpConnectException(new java.net.ConnectException("QA"));
            if (result == PricingNotificationPublisher.Outcome.UNROUTABLE)
                c.setReturned(new ReturnedMessage(m, 312, "NO_ROUTE", "rental.events.v1", "notification.created.v1"));
            if (result != PricingNotificationPublisher.Outcome.TIMEOUT)
                c.getFuture().complete(new CorrelationData.Confirm(result != PricingNotificationPublisher.Outcome.NACK, null));
            return null;
        }).when(rabbit).send(eq("rental.events.v1"), eq("notification.created.v1"), any(Message.class), any(CorrelationData.class));
        assertTrue(new PricingDispatchJob(outbox, new PricingNotificationPublisher(rabbit, Duration.ofMillis(20))).dispatchOne());
        if (result == PricingNotificationPublisher.Outcome.CONFIRMED) {
            verify(outbox).published(claim); verify(outbox, never()).retry(any(), any());
        } else {
            verify(outbox).retry(claim, result); verify(outbox, never()).published(any());
        }
    }
}
