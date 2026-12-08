package com.rental.billing.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class BillingNotificationTest {
    @Test
    void serializesVersionOneEnvelope() {
        var event = event();
        var json = JsonMapper.builder().build().readTree(event.encode());
        assertThat(json.size()).isEqualTo(7);
        assertThat(json.get("schemaVersion").isInt()).isTrue();
        assertThat(json.get("schemaVersion").asInt()).isEqualTo(1);
        assertThat(json.get("eventId").asString()).isEqualTo(event.eventId().toString());
        assertThat(json.get("eventType").asString()).isEqualTo(event.eventType().name());
        assertThat(json.get("occurredAt").asString()).isEqualTo("2026-12-08T08:00:00Z");
        assertThat(json.get("recipientUserId").asString()).isEqualTo(event.recipientUserId().toString());
        assertThat(json.get("entityId").asString()).isEqualTo(event.entityId().toString());
        assertThat(json.get("payload").isObject()).isTrue();
        assertThat(json.get("payload").get("title").asString()).isEqualTo("Gia hạn");
        assertThat(json.get("payload").get("message").asString()).isEqualTo("Yêu cầu đã được gửi.");
    }

    @Test
    void rejectsInvalidVersionRecipientAndText() {
        var event = event();
        assertThrows(IllegalArgumentException.class, () -> new BillingNotification(2, event.eventId(),
                event.eventType(), event.occurredAt(), event.recipientUserId(), event.entityId(), event.payload()));
        assertThrows(NullPointerException.class, () -> new BillingNotification(1, event.eventId(),
                event.eventType(), event.occurredAt(), null, event.entityId(), event.payload()));
        assertThrows(IllegalArgumentException.class, () -> new BillingNotification.Payload(" ", "message"));
        assertThrows(IllegalArgumentException.class, () -> new BillingNotification.Payload("a".repeat(161), "message"));
        assertThrows(IllegalArgumentException.class, () -> new BillingNotification.Payload("title", "a".repeat(1001)));
    }

    static BillingNotification event() {
        return new BillingNotification(1, UUID.randomUUID(), BillingNotification.EventType.INVOICE_EXTENSION_REQUESTED,
                Instant.parse("2026-12-08T08:00:00Z"), UUID.randomUUID(), UUID.randomUUID(),
                new BillingNotification.Payload("Gia hạn", "Yêu cầu đã được gửi."));
    }
}
