package com.rental.notification.messaging;

import com.rental.notification.entity.Notification;
import com.rental.notification.repository.NotificationRepository;
import com.rental.notification.service.NotificationService;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PricingNotificationEventTest {

    private NotificationEvent event(UUID policyId, String message) {
        return new NotificationEvent(
                1,
                UUID.randomUUID(),
                "PRICING_POLICY_CHANGED",
                Instant.now(),
                UUID.randomUUID(),
                policyId,
                new NotificationEvent.Payload(
                        "Pricing policy changed",
                        message
                )
        );
    }

    @Test
    void acceptsValidPricingChangeEvent() {
        var e = event(UUID.randomUUID(), "New pricing effective next period");

        assertDoesNotThrow(e::validate);
        assertEquals("PROPERTY", e.category());
        assertEquals("Pricing policy changed", e.notificationTitle());
        assertEquals("New pricing effective next period", e.notificationMessage());
    }

    @Test
    void rejectsMissingPolicyId() {
        var e = event(null, "Pricing changed");

        assertThrows(IllegalArgumentException.class, e::validate);
    }

    @Test
    void rejectsBlankMessage() {
        var e = event(UUID.randomUUID(), " ");

        assertThrows(IllegalArgumentException.class, e::validate);
    }

    @Test
    void persistsNotificationForCorrectRecipient() {
        var repo = mock(NotificationRepository.class);
        var service = new NotificationService(repo);
        var e = event(UUID.randomUUID(), "Pricing changed");

        service.deliverEvent(e);

        var captor = ArgumentCaptor.forClass(Notification.class);

        verify(repo).saveAndFlush(captor.capture());

        assertEquals(e.eventId(), captor.getValue().getSourceEventId());
        assertEquals(e.recipientUserId(), captor.getValue().getRecipientUserId());
        assertEquals("PROPERTY", captor.getValue().getCategory());
    }

    @Test
    void redeliveryDoesNotPersistDuplicate() {
        var repo = mock(NotificationRepository.class);
        var service = new NotificationService(repo);
        var e = event(UUID.randomUUID(), "Pricing changed");

        when(repo.existsBySourceEventId(e.eventId()))
                .thenReturn(false, true);

        service.deliverEvent(e);
        service.deliverEvent(e);

        verify(repo, times(1)).saveAndFlush(any(Notification.class));
    }
}
