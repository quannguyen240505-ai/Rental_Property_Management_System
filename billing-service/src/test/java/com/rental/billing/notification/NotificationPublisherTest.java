package com.rental.billing.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.net.ConnectException;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class NotificationPublisherTest {
    @Test
    void confirmsPersistentlyPublishedMessage() {
        dispatch(correlation -> confirm(correlation, true), null);
    }

    @Test
    void retriesAfterNack() {
        dispatch(correlation -> confirm(correlation, false), NotificationPublisher.Outcome.NACK);
    }

    @Test
    void retriesAfterConfirmTimeout() {
        dispatch(correlation -> {}, NotificationPublisher.Outcome.TIMEOUT);
    }

    @Test
    void retriesWhenBrokerReturnsMessageEvenIfAcked() {
        dispatch(correlation -> confirm(correlation, true), NotificationPublisher.Outcome.UNROUTABLE);
    }

    @Test
    void retriesAfterConnectionFailure() {
        dispatch(correlation -> {
            throw new AmqpConnectException(new ConnectException("Test broker unavailable"));
        }, NotificationPublisher.Outcome.TRANSPORT_ERROR);
    }


    @Test
    void publisherAndSchedulerAreOffByDefault() {
        new ApplicationContextRunner().withUserConfiguration(NotificationPublishingConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(CachingConnectionFactory.class);
                    assertThat(context).doesNotHaveBean(NotificationPublisher.class);
                    assertThat(context).doesNotHaveBean(NotificationDispatchJob.class);
                    assertThat(context).doesNotHaveBean("org.springframework.context.annotation.internalScheduledAnnotationProcessor");
                });
    }

    private static void confirm(CorrelationData correlation, boolean ack) {
        correlation.getFuture().complete(new CorrelationData.Confirm(ack, null));
    }

    private void dispatch(Consumer<CorrelationData> reply, NotificationPublisher.Outcome failure) {
        var rabbit = mock(RabbitTemplate.class);
        var outbox = mock(NotificationOutbox.class);
        var event = BillingNotificationTest.event();
        var claim = new NotificationOutbox.Claim(event.eventId().toString(), event.encode(), UUID.randomUUID().toString(), 1);
        when(outbox.claim()).thenReturn(Optional.of(claim)).thenReturn(Optional.empty());
        doAnswer(call -> {
            Message message = call.getArgument(2);
            CorrelationData correlation = call.getArgument(3);
            assertThat(message.getBody()).isEqualTo(event.encode());
            assertThat(message.getMessageProperties().getMessageId()).isEqualTo(claim.eventId());
            assertThat(message.getMessageProperties().getContentType()).isEqualTo("application/json");
            assertThat(message.getMessageProperties().getContentEncoding()).isEqualTo("UTF-8");
            assertThat(message.getMessageProperties().getDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
            assertThat(correlation.getId()).isEqualTo(claim.token());
            if (failure == NotificationPublisher.Outcome.UNROUTABLE) {
                correlation.setReturned(new ReturnedMessage(message, 312, "NO_ROUTE",
                        NotificationPublisher.EXCHANGE, NotificationPublisher.ROUTING_KEY));
            }
            reply.accept(correlation);
            return null;
        }).when(rabbit).send(eq("rental.events.v1"), eq("notification.created.v1"),
                any(Message.class), any(CorrelationData.class));

        var publisher = new NotificationPublisher(rabbit, Duration.ofMillis(20));
        new NotificationDispatchJob(outbox, publisher).dispatch();

        if (failure == null) {
            verify(outbox).published(claim);
            verify(outbox, never()).retry(any(), any());
            return;
        }
        verify(outbox, never()).published(any());
        verify(outbox).retry(claim, failure);
    }
}
