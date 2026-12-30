package com.rental.notification.messaging;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ViewingNotificationContractTest {
    @Test void acceptsAllViewingTransitionsAsPropertyEvents() {
        for (String type : new String[]{"VIEWING_REQUESTED", "VIEWING_CONFIRMED", "VIEWING_CANCELLED", "VIEWING_COMPLETED", "VIEWING_NO_SHOW"}) {
            var event = new NotificationEvent(1, UUID.randomUUID(), type, Instant.now(), UUID.randomUUID(), UUID.randomUUID(), new NotificationEvent.Payload("Viewing", "Room A101"));
            assertDoesNotThrow(event::validate);
            assertEquals("PROPERTY", event.category());
        }
    }
    @Test void viewingTransitionsRequireViewingId() {
        for (String type : new String[]{"VIEWING_REQUESTED", "VIEWING_CONFIRMED", "VIEWING_CANCELLED", "VIEWING_COMPLETED", "VIEWING_NO_SHOW"}) {
            var event = new NotificationEvent(1, UUID.randomUUID(), type, Instant.now(), UUID.randomUUID(), null, new NotificationEvent.Payload("Viewing", "Room A101"));
            assertThrows(IllegalArgumentException.class, event::validate);
        }
    }
}
