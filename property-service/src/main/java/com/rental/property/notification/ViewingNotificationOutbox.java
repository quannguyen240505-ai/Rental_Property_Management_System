package com.rental.property.notification;

import com.rental.property.entity.ViewingAppointment;
import com.rental.property.entity.StaffPropertyAssignment;
import com.rental.property.repository.StaffPropertyAssignmentRepository;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import com.rental.property.entity.ViewingStatus;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Writes delivery intent in the viewing transaction, never calls a remote service there. */
@Repository
public class ViewingNotificationOutbox {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcTemplate jdbc;
    private final StaffPropertyAssignmentRepository assignments;

    public ViewingNotificationOutbox(JdbcTemplate jdbc, StaffPropertyAssignmentRepository assignments) {
        this.jdbc = jdbc;
        this.assignments = assignments;
    }

    private static final DateTimeFormatter LOCAL_TIME = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");

    private String appointment(ViewingAppointment viewing) {
        return "phòng " + viewing.getRoom().getCode() + " tại "
                + viewing.getRoom().getProperty().getName() + ", lúc "
                + viewing.getStartAt().format(LOCAL_TIME) + " (giờ Việt Nam)";
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requested(ViewingAppointment viewing, Instant at) {
        notifyManagers(viewing, "VIEWING_REQUESTED", at, "Yêu cầu xem phòng mới",
                "Có khách đặt lịch xem " + appointment(viewing) + ". Vui lòng tiếp nhận lịch.");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void confirmed(ViewingAppointment viewing, Instant at) {
        notifyCustomer(viewing, "VIEWING_CONFIRMED", at, "Lịch xem phòng đã được xác nhận",
                "Lịch xem " + appointment(viewing) + " đã được tiếp nhận.");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelled(ViewingAppointment viewing, Instant at) {
        notifyManagers(viewing, "VIEWING_CANCELLED", at, "Khách đã hủy lịch xem phòng",
                "Khách đã hủy lịch xem " + appointment(viewing) + ".");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelledByManager(ViewingAppointment viewing, Instant at) {
        String title = "Quản lý đã hủy lịch xem phòng";
        String message = "Quản lý đã hủy lịch xem " + appointment(viewing) + ".";
        notifyCustomer(viewing, "VIEWING_CANCELLED", at, title, message + " Bạn có thể đặt lịch khác.");
        notifyManagers(viewing, "VIEWING_CANCELLED", at, title, message);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void finished(ViewingAppointment viewing, Instant at) {
        switch (viewing.getStatus()) {
            case COMPLETED -> notifyCustomer(viewing, "VIEWING_COMPLETED", at,
                    "Đã hoàn thành lịch xem phòng", "Lịch xem " + appointment(viewing) + " đã được ghi nhận hoàn thành.");
            case NO_SHOW -> notifyCustomer(viewing, "VIEWING_NO_SHOW", at,
                    "Cập nhật kết quả xem phòng", "Quản lý ghi nhận bạn không đến theo lịch xem "
                            + appointment(viewing) + ". Vui lòng liên hệ quản lý nếu cần hỗ trợ.");
            default -> throw new IllegalArgumentException("Expected terminal viewing result");
        }
    }

    private void notifyCustomer(ViewingAppointment viewing, String type, Instant at, String title, String message) {
        UUID recipient = viewing.getCustomerId();
        enqueue(viewing.getId(), type, recipient.toString(), recipient, at, title, message);
    }

    private void notifyManagers(ViewingAppointment viewing, String type, Instant at, String title, String message) {
        // Snapshot currently assigned staff only; never send to every STAFF or an unassigned former staff.
        var recipients = assignments.findByProperty_Id(viewing.getRoom().getProperty().getId())
                .stream().map(StaffPropertyAssignment::getStaffId).distinct().sorted().toList();
        for (UUID recipient : recipients) {
            enqueue(viewing.getId(), type, recipient.toString(), recipient, at, title, message);
        }
        // OWNER is resolved through authenticated workload lookup outside the business transaction.
        enqueue(viewing.getId(), type, "OWNER", null, at, title, message);
    }

    static UUID eventId(UUID viewing, String type, UUID recipient) {
        return UUID.nameUUIDFromBytes(("viewing-v1:" + viewing + ":" + type + ":" + recipient)
                .getBytes(StandardCharsets.UTF_8));
    }

    static byte[] encode(UUID viewing, String type, UUID recipient, Instant at, String title, String message) {
        byte[] body = JSON.writeValueAsBytes(Map.of("schemaVersion", 1,
                "eventId", eventId(viewing, type, recipient).toString(), "eventType", type,
                "entityId", viewing.toString(), "recipientUserId", recipient.toString(),
                "occurredAt", at.toString(), "payload", Map.of("title", title, "message", message)));
        if (title.isBlank() || message.isBlank() || title.length() > 160 || message.length() > 1000
                || body.length > 16384) throw new IllegalArgumentException("Invalid viewing notice");
        return body;
    }

    private void enqueue(UUID viewing, String type, String key, UUID recipient, Instant at, String title, String message) {
        jdbc.update("""
                INSERT INTO viewing_notification_outbox
                    (id, viewing_id, recipient_key, event_type, occurred_at, title, message, event_id, body)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID().toString(), viewing.toString(), key, type, at.toString(), title, message,
                recipient == null ? null : eventId(viewing, type, recipient).toString(),
                recipient == null ? null : encode(viewing, type, recipient, at, title, message));
    }

    record Claim(String id, UUID viewing, String type, Instant at, String title, String message,
                 String eventId, byte[] body, String token, int attempt) { }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public Optional<Claim> claim() {
        var rows = jdbc.query("""
                SELECT id, viewing_id, event_type, occurred_at, title, message, event_id, body, attempts
                FROM viewing_notification_outbox
                WHERE status IN ('READY', 'LEASED') AND available_at <= UTC_TIMESTAMP(6)
                ORDER BY available_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (r, i) -> new Claim(r.getString("id"), UUID.fromString(r.getString("viewing_id")),
                r.getString("event_type"), Instant.parse(r.getString("occurred_at")), r.getString("title"),
                r.getString("message"), r.getString("event_id"), r.getBytes("body"),
                UUID.randomUUID().toString(), r.getInt("attempts") + 1));
        if (rows.isEmpty()) return Optional.empty();
        Claim c = rows.getFirst();
        if (c.attempt() > PricingDeliveryOutbox.MAX_ATTEMPTS) {
            jdbc.update("UPDATE viewing_notification_outbox SET status='FAILED', lease_token=NULL, last_failure='LEASE_EXPIRED' WHERE id=?", c.id());
            return Optional.empty();
        }
        jdbc.update("""
                UPDATE viewing_notification_outbox SET status='LEASED', attempts=?, lease_token=?,
                available_at=TIMESTAMPADD(SECOND, ?, UTC_TIMESTAMP(6)) WHERE id=?
                """, c.attempt(), c.token(), PricingDeliveryOutbox.LEASE_SECONDS, c.id());
        return Optional.of(c);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean bindOwner(Claim c, String eventId, byte[] body) {
        return jdbc.update("""
                UPDATE viewing_notification_outbox SET event_id=?, body=?
                WHERE id=? AND status='LEASED' AND lease_token=? AND available_at > UTC_TIMESTAMP(6)
                  AND recipient_key='OWNER' AND body IS NULL AND event_id IS NULL
                """, eventId, body, c.id(), c.token()) == 1;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean published(Claim c) {
        return jdbc.update("""
                UPDATE viewing_notification_outbox SET status='PUBLISHED', published_at=UTC_TIMESTAMP(6),
                lease_token=NULL, last_failure=NULL WHERE id=? AND status='LEASED' AND lease_token=?
                AND available_at > UTC_TIMESTAMP(6)
                """, c.id(), c.token()) == 1;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean retry(Claim c, String reason) {
        int delay = Math.min(300, 5 << (c.attempt() - 1));
        return jdbc.update("""
                UPDATE viewing_notification_outbox SET status=?, lease_token=NULL, last_failure=?,
                available_at=TIMESTAMPADD(SECOND, ?, UTC_TIMESTAMP(6))
                WHERE id=? AND status='LEASED' AND lease_token=? AND available_at > UTC_TIMESTAMP(6)
                """, c.attempt() >= PricingDeliveryOutbox.MAX_ATTEMPTS ? "FAILED" : "READY", reason,
                delay, c.id(), c.token()) == 1;
    }
}
