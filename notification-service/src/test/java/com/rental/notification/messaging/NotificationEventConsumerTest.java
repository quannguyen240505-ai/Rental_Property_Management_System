package com.rental.notification.messaging;

import com.rental.notification.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class NotificationEventConsumerTest {
    private JsonMapper mapper;
    private NotificationService service;
    private NotificationEventConsumer consumer;

    @BeforeEach
    void setup() {
        mapper = mock(JsonMapper.class);
        service = mock(NotificationService.class);
        consumer = new NotificationEventConsumer(mapper, service);
    }

    private NotificationEvent event(String type) {
        Instant now = Instant.now();
        LocalDate before = LocalDate.of(2026, 12, 10);
        boolean requested = "INVOICE_EXTENSION_REQUESTED".equals(type);
        var payload = new NotificationEvent.Payload(null, null, UUID.randomUUID(),
                requested ? "PENDING" : "APPROVED", before, before, before.plusDays(3),
                requested ? before : before.plusDays(3), now.minusSeconds(60), requested ? null : now);
        return new NotificationEvent(1, UUID.randomUUID(), type, now,
                UUID.randomUUID(), UUID.randomUUID(), payload);
    }

    private Message message(String type, int length) {
        MessageProperties properties = new MessageProperties();
        properties.setContentType(type);
        return new Message(new byte[length], properties);
    }

    @Test
    void forwardsExtensionRequestToService() {
        var e = event("INVOICE_EXTENSION_REQUESTED");
        when(mapper.readValue(any(byte[].class), eq(NotificationEvent.class))).thenReturn(e);
        consumer.consume(message("application/json", 10));
        verify(service).deliverEvent(e);
    }

    @Test
    void forwardsExtensionResolutionToService() {
        var e = event("INVOICE_EXTENSION_RESOLVED");
        when(mapper.readValue(any(byte[].class), eq(NotificationEvent.class))).thenReturn(e);
        consumer.consume(message("application/json", 10));
        verify(service).deliverEvent(e);
    }

    @Test
    void rejectsInvalidTypeWithoutDelivery() {
        when(mapper.readValue(any(byte[].class), eq(NotificationEvent.class)))
                .thenReturn(event("UNKNOWN"));
        assertThrows(AmqpRejectAndDontRequeueException.class,
                () -> consumer.consume(message("application/json", 10)));
        verifyNoInteractions(service);
    }

    @Test
    void rejectsNonJsonAndOversizeMessages() {
        assertThrows(AmqpRejectAndDontRequeueException.class,
                () -> consumer.consume(message("text/plain", 10)));
        assertThrows(AmqpRejectAndDontRequeueException.class,
                () -> consumer.consume(message("application/json", 16 * 1024 + 1)));
        verifyNoInteractions(mapper, service);
    }

    @Test
    void rejectsMalformedPayload() {
        when(mapper.readValue(any(byte[].class), eq(NotificationEvent.class)))
                .thenThrow(new IllegalArgumentException("Malformed JSON"));
        assertThrows(AmqpRejectAndDontRequeueException.class,
                () -> consumer.consume(message("application/json", 10)));
        verifyNoInteractions(service);
    }

    @Test
    void propagatesDatabaseFailureForContainerRetry() {
        var e = event("INVOICE_EXTENSION_REQUESTED");
        when(mapper.readValue(any(byte[].class), eq(NotificationEvent.class))).thenReturn(e);
        var failure = new DataAccessResourceFailureException("database unavailable");
        doThrow(failure).when(service).deliverEvent(e);
        assertSame(failure, assertThrows(DataAccessResourceFailureException.class,
                () -> consumer.consume(message("application/json", 10))));
    }
}
