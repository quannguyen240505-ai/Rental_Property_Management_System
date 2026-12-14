package com.rental.notification.repository;

import com.rental.notification.entity.Notification;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.time.Instant;

public interface NotificationRepository extends JpaRepository<Notification, UUID> {
    List<Notification> findAllByRecipientUserIdOrderByCreatedAtDesc(UUID recipientUserId);
    Optional<Notification> findByIdAndRecipientUserId(UUID id, UUID recipientUserId);
    boolean existsBySourceEventId(UUID sourceEventId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update Notification n set n.readAt = :readAt where n.recipientUserId = :userId and n.readAt is null")
    int markAllUnreadByRecipient(@Param("userId") UUID userId, @Param("readAt") Instant readAt);
}
