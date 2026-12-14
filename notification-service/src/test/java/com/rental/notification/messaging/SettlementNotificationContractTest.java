package com.rental.notification.messaging;

import com.rental.notification.entity.Notification;
import com.rental.notification.repository.NotificationRepository;
import com.rental.notification.service.NotificationService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SettlementNotificationContractTest {
    private static final List<String> TYPES = List.of("SETTLEMENT_COMPLETED", "DEPOSIT_REFUNDED");
    private static final UUID SETTLEMENT = UUID.fromString("10994e36-5b5c-4da2-9c88-9a05a5ba9726");
    private static final UUID TENANT = UUID.fromString("53eac8f2-41ef-4548-9862-019354f3a749");
    private static final Instant OCCURRED = Instant.parse("2026-12-14T03:00:00Z");
    private final JsonMapper mapper = JsonMapper.builder().build();

    private NotificationEvent event(String type, UUID entityId, UUID recipient,
                                    NotificationEvent.Payload payload) {
        return new NotificationEvent(1, UUID.randomUUID(), type, OCCURRED,
                recipient, entityId, payload);
    }

    private NotificationEvent valid(String type) {
        return event(type, SETTLEMENT, TENANT, new NotificationEvent.Payload("  Title  ", "  Message  "));
    }

    private Message message(NotificationEvent e) throws Exception {
        // Producer wire shape: plain title/message, no extension-only fields.
        String json = """
                {"schemaVersion":1,"eventId":"%s","eventType":"%s","occurredAt":"%s",
                "recipientUserId":"%s","entityId":%s,
                "payload":{"title":"  Title  ","message":"  Message  "}}
                """.formatted(e.eventId(), e.eventType(), e.occurredAt(), e.recipientUserId(),
                e.entityId() == null ? "null" : "\"" + e.entityId() + "\"");
        var properties = new MessageProperties();
        properties.setContentType("application/json");
        return new Message(json.getBytes(StandardCharsets.UTF_8), properties);
    }

    @Test
    void acceptsBothEventTypesAsBilling() {
        for (String type : TYPES) {
            var e = valid(type);
            assertDoesNotThrow(e::validate);
            assertEquals("BILLING", e.category());
            assertEquals("Title", e.notificationTitle());
            assertEquals("Message", e.notificationMessage());
        }
    }

    @Test
    void requiresSettlementId() {
        for (String type : TYPES) {
            var e = event(type, null, TENANT, new NotificationEvent.Payload("Title", "Message"));
            assertThrows(IllegalArgumentException.class, e::validate);
        }
    }

    @Test
    void requiresRecipient() {
        for (String type : TYPES) {
            var e = event(type, SETTLEMENT, null, new NotificationEvent.Payload("Title", "Message"));
            assertThrows(IllegalArgumentException.class, e::validate);
        }
    }

    @Test
    void rejectsMissingOrBlankPayload() {
        for (String type : TYPES) {
            for (var p : List.of(new NotificationEvent.Payload(null, "Message"),
                    new NotificationEvent.Payload("Title", null), new NotificationEvent.Payload(" ", "Message"),
                    new NotificationEvent.Payload("Title", " "))) {
                assertThrows(IllegalArgumentException.class, event(type, SETTLEMENT, TENANT, p)::validate);
            }
            assertThrows(IllegalArgumentException.class, event(type, SETTLEMENT, TENANT, null)::validate);
        }
    }

    @Test
    void enforcesExistingPayloadLengthLimits() {
        for (String type : TYPES) {
            assertDoesNotThrow(event(type, SETTLEMENT, TENANT,
                    new NotificationEvent.Payload("a".repeat(160), "b".repeat(1000)))::validate);
            assertThrows(IllegalArgumentException.class, event(type, SETTLEMENT, TENANT,
                    new NotificationEvent.Payload("a".repeat(161), "Message"))::validate);
            assertThrows(IllegalArgumentException.class, event(type, SETTLEMENT, TENANT,
                    new NotificationEvent.Payload("Title", "b".repeat(1001)))::validate);
        }
    }

    @Test
    void readsActualProducerJsonAndPersistsBothDistinctEvents() throws Exception {
        var repo = mock(NotificationRepository.class);
        var consumer = new NotificationEventConsumer(mapper, new NotificationService(repo));
        var settlement = valid(TYPES.get(0));
        var refund = valid(TYPES.get(1));
        consumer.consume(message(settlement));
        consumer.consume(message(refund));
        var captured = ArgumentCaptor.forClass(Notification.class);
        verify(repo, times(2)).saveAndFlush(captured.capture());
        var saved = captured.getAllValues();
        assertEquals(settlement.eventId(), saved.get(0).getSourceEventId());
        assertEquals(refund.eventId(), saved.get(1).getSourceEventId());
        assertNotEquals(saved.get(0).getSourceEventId(), saved.get(1).getSourceEventId());
        for (var n : saved) {
            assertEquals(TENANT, n.getRecipientUserId());
            assertEquals("BILLING", n.getCategory());
            assertEquals("Title", n.getTitle());
            assertEquals("Message", n.getMessage());
        }
    }

    @Test
    void redeliveryWithSameIdDoesNotPersistTwice() throws Exception {
        for (String type : TYPES) {
            var repo = mock(NotificationRepository.class);
            var consumer = new NotificationEventConsumer(mapper, new NotificationService(repo));
            var e = valid(type);
            when(repo.existsBySourceEventId(e.eventId())).thenReturn(false, true);
            consumer.consume(message(e));
            consumer.consume(message(e));
            verify(repo, times(1)).saveAndFlush(any(Notification.class));
        }
    }

    @Test
    void invalidSettlementIdIsRejectedBeforeDelivery() throws Exception {
        for (String type : TYPES) {
            var service = mock(NotificationService.class);
            var consumer = new NotificationEventConsumer(mapper, service);
            var e = event(type, null, TENANT, new NotificationEvent.Payload("Title", "Message"));
            assertThrows(AmqpRejectAndDontRequeueException.class, () -> consumer.consume(message(e)));
            verifyNoInteractions(service);
        }
    }

    @Test
    void persistenceFailurePropagatesForListenerRetry() throws Exception {
        for (String type : TYPES) {
            var repo = mock(NotificationRepository.class);
            var consumer = new NotificationEventConsumer(mapper, new NotificationService(repo));
            var failure = new DataAccessResourceFailureException("database unavailable");
            when(repo.saveAndFlush(any(Notification.class))).thenThrow(failure);
            var e = valid(type);
            assertSame(failure, assertThrows(DataAccessResourceFailureException.class,
                    () -> consumer.consume(message(e))));
        }
    }

    @Test
    void rejectsUnknownEventAndUnsupportedSchema() {
        assertThrows(IllegalArgumentException.class, valid("DEPOSIT_REFUND_PLANNED")::validate);
        for (String type : TYPES) {
            var e = valid(type);
            var invalid = new NotificationEvent(2, e.eventId(), type, e.occurredAt(),
                    e.recipientUserId(), e.entityId(), e.payload());
            assertThrows(IllegalArgumentException.class, invalid::validate);
        }
    }
}
