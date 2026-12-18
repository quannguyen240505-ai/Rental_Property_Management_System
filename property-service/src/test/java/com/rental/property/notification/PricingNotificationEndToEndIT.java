package com.rental.property.notification;

import com.rental.property.dto.PricingContract;
import com.rental.property.service.PricingChangeOutbox;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit local QA only. Requires a running Notification consumer in the E2E vhost. */
@SpringBootTest(properties = "property.notification.publisher.enabled=true")
@ActiveProfiles("mysql-it")
class PricingNotificationEndToEndIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired PricingChangeOutbox intents;
    @Autowired PricingRecipientSnapshot snapshots;
    @Autowired PricingDeliveryOutbox deliveries;
    @Autowired PricingNotificationPublisher publisher;
    @Autowired Environment env;

    @Test void snapshotDispatchAndReplayAfterLostPublicationState() throws Exception {
        assertEquals("127.0.0.1", env.getRequiredProperty("property.notification.publisher.host"));
        int brokerPort = Integer.parseInt(env.getRequiredProperty("property.notification.publisher.port"));
        assertTrue(brokerPort > 0 && brokerPort <= 65535);
        assertEquals("thien_pricing_e2e_20261209", env.getRequiredProperty("property.notification.publisher.virtual-host"));
        assertEquals("rental_property_test_db", jdbc.queryForObject("SELECT DATABASE()", String.class));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM pricing_change_outbox WHERE status IN ('PENDING_RECIPIENTS','RESOLVING')", Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM pricing_notification_delivery WHERE status IN ('READY','LEASED')", Long.class));
        var tx = new TransactionTemplate(transactions);
        var property = UUID.randomUUID(); var prior = UUID.randomUUID(); var policy = UUID.randomUUID();
        var a = UUID.randomUUID(); var b = UUID.randomUUID();
        var date = LocalDate.of(2099, 2, 1);
        // Separate local Notification QA schema; no writes from this test to that schema.
        String notificationUrl = env.getRequiredProperty("qa.notification.datasource.url");
        var uri = java.net.URI.create(notificationUrl.substring("jdbc:".length()));
        assertEquals("mysql", uri.getScheme());
        assertEquals("127.0.0.1", uri.getHost());
        assertEquals("/notification_thien_e2e_20261209", uri.getPath());
        assertTrue(uri.getPort() > 0);
        try (Connection notification = DriverManager.getConnection(notificationUrl,
                env.getRequiredProperty("qa.notification.datasource.username"),
                env.getProperty("qa.notification.datasource.password", ""))) {
            notification.setReadOnly(true);
            assertEquals(0L, notificationCount(notification));
            tx.executeWithoutResult(status -> {
                jdbc.update("INSERT INTO properties (id,name,address) VALUES (UNHEX(REPLACE(?, '-', '')), 'Pricing E2E QA', 'QA')", property.toString());
                for (int v = 1; v <= 2; v++) {
                    jdbc.update("""
                            INSERT INTO pricing_policies (id, property_id, version, effective_from, effective_to, created_by)
                            VALUES (UNHEX(REPLACE(?, '-', '')), UNHEX(REPLACE(?, '-', '')), ?, ?, ?, UNHEX(REPLACE(?, '-', '')))
                            """, (v == 1 ? prior : policy).toString(), property.toString(), v,
                            v == 1 ? date.minusMonths(1) : date, v == 1 ? date : null, UUID.randomUUID().toString());
                }
                intents.enqueue(property, new PricingContract.Policy(prior,1,date.minusMonths(1),date,List.of()),
                        new PricingContract.Policy(policy,2,date,null,List.of(),"QA E2E price change"));
            });
            try {
                var intent = snapshots.claim().orElseThrow();
                assertEquals(property, intent.propertyId());
                var publication = jdbc.queryForObject("SELECT occurred_at FROM pricing_change_outbox WHERE id=UNHEX(REPLACE(?, '-', ''))",
                        (rs, n) -> rs.getObject("occurred_at", LocalDateTime.class).toInstant(ZoneOffset.UTC), intent.intentId().toString());
                assertEquals(publication, intent.occurredAt());
                assertTrue(snapshots.complete(intent, List.of(a,b,a)));
                var ids = jdbc.queryForList("SELECT event_id FROM pricing_notification_delivery WHERE intent_id=UNHEX(REPLACE(?, '-', ''))", String.class, intent.intentId().toString());
                assertEquals(2, ids.size());
                var first = deliveries.claim().orElseThrow();
                assertTrue(ids.contains(first.eventId()));
                assertEquals(PricingNotificationPublisher.Outcome.CONFIRMED, publisher.publish(first));
                awaitNotification(notification, first.eventId(), first.body());
                assertEquals("LEASED", state(first.eventId()));
                // Simulate crash after broker ACK and before marking PUBLISHED. No sleep or broker shutdown.
                jdbc.update("UPDATE pricing_notification_delivery SET available_at='2000-01-01 00:00:00' WHERE event_id=?", first.eventId());
                var job = new PricingDispatchJob(deliveries, publisher);
                assertTrue(job.dispatchOne());
                assertEquals("PUBLISHED", state(first.eventId()));
                assertEquals(2, jdbc.queryForObject("SELECT attempts FROM pricing_notification_delivery WHERE event_id=?", Integer.class, first.eventId()));
                assertArrayEquals(first.body(), jdbc.queryForObject("SELECT body FROM pricing_notification_delivery WHERE event_id=?", byte[].class, first.eventId()));
                var second = ids.stream().filter(id -> !id.equals(first.eventId())).findFirst().orElseThrow();
                assertTrue(job.dispatchOne());
                assertEquals("PUBLISHED", state(second));
                assertEquals(1, jdbc.queryForObject("SELECT attempts FROM pricing_notification_delivery WHERE event_id=?", Integer.class, second));
                byte[] secondBody = jdbc.queryForObject("SELECT body FROM pricing_notification_delivery WHERE event_id=?", byte[].class, second);
                // A second distinct delivery acts as a processing barrier with the single QA consumer.
                awaitNotification(notification, second, secondBody);
                awaitNotification(notification, first.eventId(), first.body());
                assertEquals(2L, notificationCount(notification));
                assertFalse(job.dispatchOne());
                System.out.println("QA REPLAY EVENT=" + first.eventId() + " SECOND EVENT=" + second);
                System.out.println("SNAPSHOT=2, DELIVERIES=PUBLISHED:2, ATTEMPTS=2+1, NOTIFICATIONS=2");
            } finally {
                tx.executeWithoutResult(status -> {
                    jdbc.update("DELETE d FROM pricing_notification_delivery d JOIN pricing_change_outbox o ON d.intent_id=o.id WHERE o.property_id=UNHEX(REPLACE(?, '-', ''))", property.toString());
                    jdbc.update("DELETE FROM pricing_change_outbox WHERE property_id=UNHEX(REPLACE(?, '-', ''))", property.toString());
                    jdbc.update("DELETE FROM pricing_policies WHERE property_id=UNHEX(REPLACE(?, '-', ''))", property.toString());
                    jdbc.update("DELETE FROM properties WHERE id=UNHEX(REPLACE(?, '-', ''))", property.toString());
                });
            }
        }
    }

    private String state(String event) {
        return jdbc.queryForObject("SELECT status FROM pricing_notification_delivery WHERE event_id=?", String.class, event);
    }
    private long notificationCount(Connection db) throws Exception {
        try (var stmt = db.prepareStatement("SELECT COUNT(*) FROM notifications"); var rs = stmt.executeQuery()) {
            assertTrue(rs.next()); return rs.getLong(1);
        }
    }
    private void awaitNotification(Connection db, String event, byte[] body) throws Exception {
        var json = JsonMapper.builder().build().readTree(body);
        var recipient = json.get("recipientUserId").asText().replace("-", "").toUpperCase(java.util.Locale.ROOT);
        var expected = event.replace("-", "").toUpperCase(java.util.Locale.ROOT);
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(15).toNanos();
        try (var stmt = db.prepareStatement("""
                SELECT CASE WHEN OCTET_LENGTH(recipient_user_id)=16 THEN HEX(recipient_user_id)
                    ELSE UPPER(REPLACE(CAST(recipient_user_id AS CHAR),'-','')) END AS recipient,
                    category,title,message FROM notifications
                WHERE (CASE WHEN OCTET_LENGTH(source_event_id)=16 THEN HEX(source_event_id)
                    ELSE UPPER(REPLACE(CAST(source_event_id AS CHAR),'-','')) END)=?
                """)) {
            stmt.setString(1, expected);
            do {
                try (var rs = stmt.executeQuery()) {
                    if (rs.next()) {
                        assertEquals(recipient, rs.getString("recipient"));
                        assertEquals("PROPERTY", rs.getString("category"));
                        assertEquals(json.get("payload").get("title").asText(), rs.getString("title"));
                        assertEquals(json.get("payload").get("message").asText(), rs.getString("message"));
                        assertFalse(rs.next(), "Duplicate source event"); return;
                    }
                }
                Thread.sleep(200);
            } while (System.nanoTime() < deadline);
        }
        fail("Notification not persisted for event " + event);
    }
}
