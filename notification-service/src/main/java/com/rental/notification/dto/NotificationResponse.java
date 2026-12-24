package com.rental.notification.dto;

import com.rental.notification.entity.Notification;
import java.time.Instant;
import java.util.UUID;

public record NotificationResponse(UUID id, String title, String message, String category, boolean read,
        Instant createdAt, Instant readAt, String eventType, UUID entityId) {
    public NotificationResponse(UUID id, String title, String message, String category, boolean read,
                                Instant createdAt, Instant readAt) {
        this(id, title, message, category, read, createdAt, readAt, null, null);
    }
	public static NotificationResponse from(Notification n) {
		return new NotificationResponse(n.getId(), n.getTitle(), n.getMessage(), n.getCategory(), n.getReadAt() != null,
				n.getCreatedAt(), n.getReadAt(), n.getEventType(), n.getEntityId());
	}
}
