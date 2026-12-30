package com.rental.notification.messaging;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class BillingExtensionContractTest {
    private static final LocalDate BEFORE = LocalDate.parse("2026-12-10");
    private static final LocalDate REQUESTED = BEFORE.plusDays(3);
    private static final Instant START = Instant.parse("2026-12-05T10:00:00Z");
    private static final Instant END = START.plusSeconds(60);

    private NotificationEvent event(String status, LocalDate original, LocalDate before,
                                    LocalDate effective, Instant requestedAt, Instant resolvedAt) {
        boolean pending = "PENDING".equals(status);
        return new NotificationEvent(1, UUID.randomUUID(), pending ? "INVOICE_EXTENSION_REQUESTED"
                : "INVOICE_EXTENSION_RESOLVED", END, UUID.randomUUID(), UUID.randomUUID(),
                new NotificationEvent.Payload("producer title", "producer message", UUID.randomUUID(),
                        status, original, before, REQUESTED, effective, requestedAt, resolvedAt));
    }

    @Test void acceptsLegacyRejectedWithoutOriginalDueDate() {
        var e = event("REJECTED", null, BEFORE, BEFORE, START, END);
        assertDoesNotThrow(e::validate);
        assertEquals("BILLING", e.category());
        assertTrue(e.notificationMessage().contains(BEFORE.toString()));
    }

    @Test void rejectsPendingWithoutOriginalDueDate() {
        assertThrows(IllegalArgumentException.class,
                event("PENDING", null, BEFORE, BEFORE, START, null)::validate);
    }

    @Test void rejectsApprovedWithoutOriginalDueDate() {
        assertThrows(IllegalArgumentException.class,
                event("APPROVED", null, BEFORE, REQUESTED, START, END)::validate);
    }

    @Test void rejectsLegacyRejectedWithoutEffectiveDueDate() {
        assertThrows(IllegalArgumentException.class,
                event("REJECTED", null, BEFORE, null, START, END)::validate);
    }

    @Test void rejectsLegacyRejectedWithoutBeforeDate() {
        assertThrows(IllegalArgumentException.class,
                event("REJECTED", null, null, BEFORE, START, END)::validate);
    }

    @Test void rejectsMissingOrReversedTransitionTimes() {
        assertThrows(IllegalArgumentException.class,
                event("REJECTED", null, BEFORE, BEFORE, null, END)::validate);
        assertThrows(IllegalArgumentException.class,
                event("REJECTED", null, BEFORE, BEFORE, START, null)::validate);
        assertThrows(IllegalArgumentException.class,
                event("REJECTED", null, BEFORE, BEFORE, START, START.minusSeconds(1))::validate);
    }

    @Test void rejectsOriginalDueDateAfterBeforeDate() {
        assertThrows(IllegalArgumentException.class,
                event("REJECTED", BEFORE.plusDays(1), BEFORE, BEFORE, START, END)::validate);
    }

    @Test void acceptsLegacyRejectedJsonWithAgreedTimestampNames() throws Exception {
        var json = """
                {"schemaVersion":1,"eventId":"751dd4e7-0384-4abe-8a46-222ba9d9464a",
                "eventType":"INVOICE_EXTENSION_RESOLVED","occurredAt":"2026-12-05T10:01:00Z",
                "recipientUserId":"53eac8f2-41ef-4548-9862-019354f3a749",
                "entityId":"10994e36-5b5c-4da2-9c88-9a05a5ba9726",
                "payload":{"extensionRequestId":"49002f2b-0920-428d-9812-c383615c427e",
                "title":"ignored","message":"ignored","status":"REJECTED","originalDueDate":null,
                "dueDateBeforeRequest":"2026-12-10","requestedDueDate":"2026-12-13",
                "effectiveDueDate":"2026-12-10","requestedAt":"2026-12-05T10:00:00Z",
                "resolvedAt":"2026-12-05T10:01:00Z"}}
                """;
        var e = JsonMapper.builder().build().readValue(json, NotificationEvent.class);
        assertDoesNotThrow(e::validate);
        assertEquals(START, e.payload().requestedAt());
        assertEquals(END, e.payload().resolvedAt());
    }
}
