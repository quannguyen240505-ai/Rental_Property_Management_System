package com.rental.notification.messaging;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

/**
 * v1 delivery event. One eventId describes ONE notification for ONE recipient.
 * Producers must publish to the private broker with authorized credentials.
 */
public record NotificationEvent(
        int schemaVersion,
        UUID eventId,
        String eventType,
        Instant occurredAt,
        UUID recipientUserId,
        UUID entityId,
        Payload payload) {

    private static final Set<String> ALLOWED_TYPES = Set.of(
            "CONTRACT_ACTIVATED", "VIEWING_ASSIGNED", "VIEWING_REQUESTED", "VIEWING_CONFIRMED",
            "VIEWING_CANCELLED", "VIEWING_COMPLETED", "VIEWING_NO_SHOW", "INVOICE_ISSUED",
            "PAYMENT_SUCCEEDED", "REQUEST_RESOLVED", "SYSTEM_NOTICE",
            "INVOICE_EXTENSION_REQUESTED", "INVOICE_EXTENSION_RESOLVED", "PRICING_POLICY_CHANGED", "SETTLEMENT_COMPLETED", "DEPOSIT_REFUNDED");

    public record Payload(String title, String message, UUID extensionRequestId,
                          String status, LocalDate originalDueDate, LocalDate dueDateBeforeRequest,
                          LocalDate requestedDueDate, LocalDate effectiveDueDate,
                          Instant requestedAt, Instant resolvedAt) {
        public Payload(String title, String message) {
            this(title, message, null, null, null, null, null, null, null, null);
        }
    }

    private boolean extensionEvent() {
        return "INVOICE_EXTENSION_REQUESTED".equals(eventType)
                || "INVOICE_EXTENSION_RESOLVED".equals(eventType);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid notification event v1");
    }

    /** Invalid messages go to the DLQ; never use arbitrary values as database categories. */
    public void validate() {
        if (schemaVersion != 1 || eventId == null || recipientUserId == null
                || occurredAt == null || eventType == null || !ALLOWED_TYPES.contains(eventType)
                || payload == null) {
            throw invalid();
        }
        if (("PRICING_POLICY_CHANGED".equals(eventType)
                || "SETTLEMENT_COMPLETED".equals(eventType)
                || "DEPOSIT_REFUNDED".equals(eventType)
                || "VIEWING_REQUESTED".equals(eventType)
                || "VIEWING_CONFIRMED".equals(eventType)
                || "VIEWING_CANCELLED".equals(eventType)
                || "VIEWING_COMPLETED".equals(eventType)
                || "VIEWING_NO_SHOW".equals(eventType)) && entityId == null) throw invalid();
        if (!extensionEvent()) {
            if (payload.title() == null || payload.title().isBlank()
                    || payload.message() == null || payload.message().isBlank()
                    || payload.title().trim().length() > 160
                    || payload.message().trim().length() > 1000) {
                throw invalid();
            }
            return;
        }
        if (entityId == null || payload.extensionRequestId() == null || payload.status() == null
                || payload.dueDateBeforeRequest() == null
                || payload.requestedDueDate() == null || payload.effectiveDueDate() == null
                || payload.requestedAt() == null || payload.requestedAt().isAfter(occurredAt)
                || (payload.originalDueDate() != null && payload.dueDateBeforeRequest().isBefore(payload.originalDueDate()))
                || !payload.requestedDueDate().isAfter(payload.dueDateBeforeRequest())) {
            throw invalid();
        }
        if ("INVOICE_EXTENSION_REQUESTED".equals(eventType)) {
            if (!"PENDING".equals(payload.status()) || payload.originalDueDate() == null || payload.resolvedAt() != null
                    || !payload.effectiveDueDate().equals(payload.dueDateBeforeRequest())) {
                throw invalid();
            }
        } else {
            if (payload.resolvedAt() == null || payload.resolvedAt().isBefore(payload.requestedAt())
                    || payload.resolvedAt().isAfter(occurredAt)) {
                throw invalid();
            }
            switch (payload.status()) {
                case "APPROVED" -> {
                    if (payload.originalDueDate() == null || !payload.requestedDueDate().equals(payload.effectiveDueDate())) throw invalid();
                }
                case "REJECTED" -> { /* Use Billing's actual effective due date at review. */ }
                default -> throw invalid();
            }
        }
    }

    // Extension text belongs to the consumer, not a user-provided producer string.
    public String notificationTitle() {
        if (!extensionEvent()) return payload.title().trim();
        return switch (payload.status()) {
            case "PENDING" -> "Yêu cầu gia hạn hóa đơn";
            case "APPROVED" -> "Yêu cầu gia hạn hóa đơn được duyệt";
            case "REJECTED" -> "Yêu cầu gia hạn hóa đơn bị từ chối";
            default -> throw invalid();
        };
    }

    public String notificationMessage() {
        if (!extensionEvent()) return payload.message().trim();
        return switch (payload.status()) {
            case "PENDING" -> "Bạn có yêu cầu gia hạn hóa đơn đến ngày "
                    + payload.requestedDueDate() + " cần xử lý.";
            case "APPROVED" -> "Yêu cầu gia hạn hóa đơn đã được duyệt. Hạn thanh toán mới: "
                    + payload.effectiveDueDate() + ".";
            case "REJECTED" -> "Yêu cầu gia hạn hóa đơn không được duyệt. Hạn thanh toán hiện tại: "
                    + payload.effectiveDueDate() + ".";
            default -> throw invalid();
        };
    }

    public String category() {
        return switch (eventType) {
            case "CONTRACT_ACTIVATED", "REQUEST_RESOLVED" -> "RENTAL";
            case "VIEWING_ASSIGNED", "VIEWING_REQUESTED", "VIEWING_CONFIRMED",
                    "VIEWING_CANCELLED", "VIEWING_COMPLETED", "VIEWING_NO_SHOW", "PRICING_POLICY_CHANGED" -> "PROPERTY";
            case "INVOICE_ISSUED", "INVOICE_EXTENSION_REQUESTED", "INVOICE_EXTENSION_RESOLVED",
                    "SETTLEMENT_COMPLETED", "DEPOSIT_REFUNDED" -> "BILLING";
            case "PAYMENT_SUCCEEDED" -> "PAYMENT";
            case "SYSTEM_NOTICE" -> "SYSTEM";
            default -> throw new IllegalArgumentException("Unsupported notification event type");
        };
    }
}
