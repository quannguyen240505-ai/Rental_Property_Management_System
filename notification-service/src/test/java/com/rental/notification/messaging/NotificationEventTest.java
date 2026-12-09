package com.rental.notification.messaging;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import java.util.Set;
import org.junit.jupiter.api.Test;

class NotificationEventTest {
    private NotificationEvent valid(String type) {
        return new NotificationEvent(1, UUID.randomUUID(), type, Instant.parse("2026-12-06T10:00:00Z"),
                UUID.randomUUID(), UUID.randomUUID(),
                type.startsWith("INVOICE_EXTENSION_") ? extensionPayload(type, "INVOICE_EXTENSION_REQUESTED".equals(type) ? "PENDING" : "APPROVED")
                        : new NotificationEvent.Payload("  Hóa đơn  ", "  Có hóa đơn mới  "));
    }

    @Test
    void acceptsV1AndMapsEventTypeToCategory() {
        assertDoesNotThrow(() -> valid("INVOICE_ISSUED").validate());
        assertEquals("BILLING", valid("INVOICE_ISSUED").category());
        assertEquals("RENTAL", valid("CONTRACT_ACTIVATED").category());
        assertEquals("PROPERTY", valid("VIEWING_ASSIGNED").category());
        assertEquals("PAYMENT", valid("PAYMENT_SUCCEEDED").category());
        assertEquals("SYSTEM", valid("SYSTEM_NOTICE").category());
    }

    @Test
    void acceptsExtensionRequestAndResolutionAsBillingEvents() {
        for (String type : Set.of("INVOICE_EXTENSION_REQUESTED", "INVOICE_EXTENSION_RESOLVED")) {
            var event = valid(type);
            assertDoesNotThrow(event::validate);
            assertEquals("BILLING", event.category());
        }
    }

    @Test
    void requiresEntityIdForExtensionEvents() {
        for (String type : Set.of("INVOICE_EXTENSION_REQUESTED", "INVOICE_EXTENSION_RESOLVED")) {
            var event = valid(type);
            var invalid = new NotificationEvent(1, event.eventId(), type, event.occurredAt(),
                    event.recipientUserId(), null, event.payload());
            assertThrows(IllegalArgumentException.class, invalid::validate);
        }
    }

    @Test
    void rejectsNullTypeAsInvalidEvent() {
        var event = valid("SYSTEM_NOTICE");
        var invalid = new NotificationEvent(1, event.eventId(), null, event.occurredAt(),
                event.recipientUserId(), event.entityId(), event.payload());
        assertThrows(IllegalArgumentException.class, invalid::validate);
    }

    @Test
    void rejectsUnknownSchemaVersion() {
        var e = valid("SYSTEM_NOTICE");
        var wrong = new NotificationEvent(2, e.eventId(), e.eventType(), e.occurredAt(),
                e.recipientUserId(), e.entityId(), e.payload());
        assertThrows(IllegalArgumentException.class, wrong::validate);
    }

    @Test
    void rejectsUnknownEventTypeOrMissingRecipient() {
        assertThrows(IllegalArgumentException.class, () -> valid("OTHER").validate());
        var e = valid("SYSTEM_NOTICE");
        var missingRecipient = new NotificationEvent(1, e.eventId(), e.eventType(),
                e.occurredAt(), null, e.entityId(), e.payload());
        assertThrows(IllegalArgumentException.class, missingRecipient::validate);
    }

    @Test
    void rejectsBlankOrOversizedMessages() {
        var e = valid("SYSTEM_NOTICE");
        assertThrows(IllegalArgumentException.class, () -> new NotificationEvent(1,
                e.eventId(), e.eventType(), e.occurredAt(), e.recipientUserId(), e.entityId(),
                new NotificationEvent.Payload(" ", "text")).validate());
        assertThrows(IllegalArgumentException.class, () -> new NotificationEvent(1,
                e.eventId(), e.eventType(), e.occurredAt(), e.recipientUserId(), e.entityId(),
                new NotificationEvent.Payload("title", "a".repeat(1001))).validate());
    }

    private static NotificationEvent.Payload extensionPayload(String type, String status) {
        LocalDate before = LocalDate.of(2026, 12, 10);
        LocalDate requested = before.plusDays(3);
        return new NotificationEvent.Payload(null, null, UUID.randomUUID(), status,
                before.minusDays(2), before, requested,
                "APPROVED".equals(status) ? requested : before,
                Instant.parse("2026-12-05T10:00:00Z"),
                "INVOICE_EXTENSION_REQUESTED".equals(type) ? null : Instant.parse("2026-12-06T09:00:00Z"));
    }

    private NotificationEvent withPayload(String type, NotificationEvent.Payload payload) {
        var e = valid(type);
        return new NotificationEvent(1, e.eventId(), type, e.occurredAt(), e.recipientUserId(), e.entityId(), payload);
    }

    @Test
    void rejectsLegacyTextOnlyExtensionPayload() {
        var e = withPayload("INVOICE_EXTENSION_REQUESTED", new NotificationEvent.Payload("title", "message"));
        assertThrows(IllegalArgumentException.class, e::validate);
    }

    @Test
    void rejectsWrongTransitionAndClosedPaid() {
        for (String status : Set.of("APPROVED", "REJECTED", "CLOSED_PAID")) {
            var e = withPayload("INVOICE_EXTENSION_REQUESTED", extensionPayload("INVOICE_EXTENSION_REQUESTED", status));
            assertThrows(IllegalArgumentException.class, e::validate);
        }
        for (String status : Set.of("PENDING", "CLOSED_PAID")) {
            var e = withPayload("INVOICE_EXTENSION_RESOLVED", extensionPayload("INVOICE_EXTENSION_RESOLVED", status));
            assertThrows(IllegalArgumentException.class, e::validate);
        }
    }

    @Test
    void rejectsMissingExtensionIdAndWrongEffectiveDate() {
        var p = extensionPayload("INVOICE_EXTENSION_RESOLVED", "APPROVED");
        var missing = new NotificationEvent.Payload(null, null, null, p.status(), p.originalDueDate(),
                p.dueDateBeforeRequest(), p.requestedDueDate(), p.effectiveDueDate(), p.requestedAt(), p.resolvedAt());
        var wrongDate = new NotificationEvent.Payload(null, null, p.extensionRequestId(), p.status(), p.originalDueDate(),
                p.dueDateBeforeRequest(), p.requestedDueDate(), p.dueDateBeforeRequest(), p.requestedAt(), p.resolvedAt());
        assertThrows(IllegalArgumentException.class, withPayload("INVOICE_EXTENSION_RESOLVED", missing)::validate);
        assertThrows(IllegalArgumentException.class, withPayload("INVOICE_EXTENSION_RESOLVED", wrongDate)::validate);
    }

    @Test
    void rendersDistinctApprovedAndRejectedContent() {
        var approved = withPayload("INVOICE_EXTENSION_RESOLVED", extensionPayload("INVOICE_EXTENSION_RESOLVED", "APPROVED"));
        var rejected = withPayload("INVOICE_EXTENSION_RESOLVED", extensionPayload("INVOICE_EXTENSION_RESOLVED", "REJECTED"));
        assertDoesNotThrow(approved::validate);
        assertDoesNotThrow(rejected::validate);
        assertNotEquals(approved.notificationTitle(), rejected.notificationTitle());
        assertTrue(approved.notificationMessage().contains("2026-12-13"));
        assertTrue(rejected.notificationMessage().contains("2026-12-10"));
    }

    @Test
    void deserializesStructuredJsonWithRealMapper() throws Exception {
        String json = """
                {"schemaVersion":1,"eventId":"751dd4e7-0384-4abe-8a46-222ba9d9464a",
                "eventType":"INVOICE_EXTENSION_REQUESTED","occurredAt":"2026-12-06T10:00:00Z",
                "recipientUserId":"53eac8f2-41ef-4548-9862-019354f3a749",
                "entityId":"10994e36-5b5c-4da2-9c88-9a05a5ba9726",
                "payload":{"extensionRequestId":"49002f2b-0920-428d-9812-c383615c427e","status":"PENDING",
                "originalDueDate":"2026-12-08","dueDateBeforeRequest":"2026-12-10",
                "requestedDueDate":"2026-12-13","effectiveDueDate":"2026-12-10",
                "requestedAt":"2026-12-05T10:00:00Z","resolvedAt":null}}
                """;
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        var e = mapper.readValue(json, NotificationEvent.class);
        assertDoesNotThrow(e::validate);
        assertEquals(LocalDate.of(2026,12,13), e.payload().requestedDueDate());
        assertEquals("BILLING", e.category());
    }
}
