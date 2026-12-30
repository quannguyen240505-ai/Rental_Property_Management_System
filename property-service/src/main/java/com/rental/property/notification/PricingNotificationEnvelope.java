package com.rental.property.notification;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;

/** Store serialized bytes once; retries must never regenerate event identity or body. */
final class PricingNotificationEnvelope {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private PricingNotificationEnvelope() {}

    static byte[] encode(UUID eventId, UUID recipient, UUID policyId, int version,
                         LocalDate effectiveFrom, String reason, Instant occurredAt) {
        String message = "Bảng giá phiên bản " + version
                + (version == 1 ? " có hiệu lực từ ngày " : " thay đổi từ ngày ") + effectiveFrom
                + (reason == null ? "" : ". Lý do: " + reason)
                + ". Đơn giá áp dụng theo kỳ thanh toán của hợp đồng.";
        if (message.length() > 1000) throw new IllegalArgumentException("Pricing message too long");
        byte[] body = JSON.writeValueAsBytes(Map.of(
                "schemaVersion", 1, "eventId", eventId.toString(),
                "eventType", "PRICING_POLICY_CHANGED", "occurredAt", occurredAt.toString(),
                "recipientUserId", recipient.toString(), "entityId", policyId.toString(),
                "payload", Map.of("title", "Thay đổi bảng giá dịch vụ", "message", message)));
        if (body.length > 16384) throw new IllegalArgumentException("Pricing event too large");
        return body;
    }
}
