package com.rental.notification.service;

import com.rental.notification.entity.Notification;
import com.rental.notification.messaging.NotificationEvent;
import com.rental.notification.repository.NotificationRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class NotificationAccessTest {

    private static NotificationEvent extensionEvent(String type) {
        var createdAt = Instant.parse("2026-12-05T10:00:00Z");
        var reviewedAt = Instant.parse("2026-12-06T10:00:00Z");

        var before = java.time.LocalDate.of(2026, 12, 10);
        var requested = before.plusDays(3);

        boolean pending = "INVOICE_EXTENSION_REQUESTED".equals(type);

        var payload = new NotificationEvent.Payload(
                null,
                null,
                UUID.randomUUID(),
                pending ? "PENDING" : "APPROVED",
                before,
                before,
                requested,
                pending ? before : requested,
                createdAt,
                pending ? null : reviewedAt
        );

        return new NotificationEvent(
                1,
                UUID.randomUUID(),
                type,
                pending ? createdAt : reviewedAt,
                UUID.randomUUID(),
                UUID.randomUUID(),
                payload
        );
    }

    @Test
    void bulkReadOnlyUpdatesAuthenticatedRecipientAndReturnsInbox() {
        var repo = mock(NotificationRepository.class);
        var service = new NotificationService(repo);
        UUID userId = UUID.randomUUID();
        var n = new Notification(userId, "Title", "Message", "PROPERTY");
        n.markRead();
        Instant firstRead = n.getReadAt();
        when(repo.findAllByRecipientUserIdOrderByCreatedAtDesc(userId)).thenReturn(List.of(n));
        var result = service.markAllRead(userId);
        assertEquals(1, result.size());
        assertTrue(result.getFirst().read());
        assertEquals(firstRead, result.getFirst().readAt());
        var ordered = inOrder(repo);
        ordered.verify(repo).markAllUnreadByRecipient(eq(userId), any(Instant.class));
        ordered.verify(repo).findAllByRecipientUserIdOrderByCreatedAtDesc(userId);
        verifyNoMoreInteractions(repo);
    }

    @Test
    void retrievesOnlyNotificationsOfCurrentUser() {
        var repo = mock(NotificationRepository.class);
        var service = new NotificationService(repo);
        var userId = UUID.randomUUID();
        var n = new Notification(userId, "Title", "Message", "BILLING");
        when(repo.findAllByRecipientUserIdOrderByCreatedAtDesc(userId)).thenReturn(List.of(n));
        var result = service.myNotifications(userId);
        assertEquals(1, result.size());
        assertEquals("Title", result.getFirst().title());
        assertFalse(result.getFirst().read());
        assertNull(result.getFirst().eventType());
        assertNull(result.getFirst().entityId());
        verify(repo).findAllByRecipientUserIdOrderByCreatedAtDesc(userId);
        verifyNoMoreInteractions(repo);
    }

    @Test
    void otherUsersNotificationReturnsNotFound() {
        var repo = mock(NotificationRepository.class);
        var service = new NotificationService(repo);
        var userId = UUID.randomUUID();
        var notificationId = UUID.randomUUID();
        when(repo.findByIdAndRecipientUserId(notificationId, userId)).thenReturn(Optional.empty());
        var error = assertThrows(ResponseStatusException.class,
                () -> service.markRead(userId, notificationId));
        assertEquals(404, error.getStatusCode().value());
        verify(repo).findByIdAndRecipientUserId(notificationId, userId);
        verifyNoMoreInteractions(repo);
    }

    @Test
    void markingReadTwicePreservesOriginalReadTime() {
        var repo = mock(NotificationRepository.class);
        var service = new NotificationService(repo);
        var userId = UUID.randomUUID();
        var notificationId = UUID.randomUUID();
        var n = new Notification(userId, "Title", "Message", "BILLING");
        when(repo.findByIdAndRecipientUserId(notificationId, userId)).thenReturn(Optional.of(n));
        var first = service.markRead(userId, notificationId);
        var second = service.markRead(userId, notificationId);
        assertTrue(first.read());
        assertNotNull(first.readAt());
        assertEquals(first.readAt(), second.readAt());
    }

    @Test
    void extensionEventPersistsRecipientAndBillingCategory() {
        var repo = mock(NotificationRepository.class);
        var service = new NotificationService(repo);
        for (String type : List.of("INVOICE_EXTENSION_REQUESTED", "INVOICE_EXTENSION_RESOLVED")) {
            var e = extensionEvent(type);
            service.deliverEvent(e);
            var captor = ArgumentCaptor.forClass(Notification.class);
            verify(repo).saveAndFlush(captor.capture());
            assertEquals(e.eventId(), captor.getValue().getSourceEventId());
            assertEquals(e.recipientUserId(), captor.getValue().getRecipientUserId());
            assertEquals("BILLING", captor.getValue().getCategory());
            clearInvocations(repo);
        }
    }

    @Test
    void extensionRedeliveryDoesNotCreateAnotherNotification() {
        var repo = mock(NotificationRepository.class);
        var service = new NotificationService(repo);
        var e = extensionEvent("INVOICE_EXTENSION_RESOLVED");
        when(repo.existsBySourceEventId(e.eventId())).thenReturn(true);
        service.deliverEvent(e);
        verify(repo, never()).saveAndFlush(any(Notification.class));
    }
}
