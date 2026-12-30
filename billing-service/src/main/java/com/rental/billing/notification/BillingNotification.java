package com.rental.billing.notification;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

import tools.jackson.databind.json.JsonMapper;

public record BillingNotification(Integer schemaVersion, UUID eventId, EventType eventType,
        Instant occurredAt, UUID recipientUserId, UUID entityId, EventPayload payload) {

    private static final int MAX_BYTES = 16 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public enum EventType { INVOICE_EXTENSION_REQUESTED, INVOICE_EXTENSION_RESOLVED, INVOICE_ISSUED, PAYMENT_SUCCEEDED, SETTLEMENT_COMPLETED, DEPOSIT_REFUNDED }

    public sealed interface EventPayload permits Payload, ExtensionPayload {}

    public record ExtensionPayload(UUID extensionRequestId, String status, LocalDate originalDueDate,
            LocalDate dueDateBeforeRequest, LocalDate requestedDueDate, LocalDate effectiveDueDate,
            String requestedAt, String resolvedAt) implements EventPayload {}

    public record Payload(String title, String message) implements EventPayload {
        public Payload {
            requireText(title, 160);
            requireText(message, 1000);
        }

        private static void requireText(String value, int maxLength) {
            if (value == null || value.isBlank() || value.length() > maxLength) {
                throw new IllegalArgumentException("Invalid notification text");
            }
        }
    }

    public BillingNotification {
        if (!Integer.valueOf(1).equals(schemaVersion)) {
            throw new IllegalArgumentException("Unsupported notification schema version");
        }
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(recipientUserId, "recipientUserId");
        Objects.requireNonNull(entityId, "entityId");
        Objects.requireNonNull(payload, "payload");
    }

    byte[] encode() {
        // Instant.toString guarantees the wire format independently of the API mapper.
        byte[] body = JSON.writeValueAsBytes(new WireEvent(schemaVersion, eventId, eventType,
                occurredAt.toString(), recipientUserId, entityId, payload));
        if (body.length > MAX_BYTES) {
            throw new IllegalArgumentException("Notification envelope exceeds 16 KiB");
        }
        return body;
    }

    private record WireEvent(Integer schemaVersion, UUID eventId, EventType eventType,
            String occurredAt, UUID recipientUserId, UUID entityId, EventPayload payload) {}
}
