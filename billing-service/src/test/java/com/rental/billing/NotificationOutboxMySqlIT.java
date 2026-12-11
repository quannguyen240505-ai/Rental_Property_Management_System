package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.rental.billing.notification.BillingNotification;
import com.rental.billing.notification.NotificationOutbox;
import com.rental.billing.notification.NotificationPublisher.Outcome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.IllegalTransactionStateException;

class NotificationOutboxMySqlIT extends MySqlIntegrationTestSupport {
    @Autowired private NotificationOutbox outbox;

    private final UUID eventId = UUID.randomUUID();
    private final BillingNotification event = new BillingNotification(1, eventId,
            BillingNotification.EventType.INVOICE_EXTENSION_REQUESTED, Instant.parse("2026-12-08T08:00:00Z"),
            UUID.randomUUID(), UUID.randomUUID(), new BillingNotification.Payload("Extension", "Request received"));

    @AfterEach
    void removeEvent() {
        if (jdbc != null) {
            jdbc.update("DELETE FROM billing_notification_outbox WHERE event_id = ?", eventId.toString());
        }
    }

    @Test
    void enqueueRequiresBusinessTransactionAndRollsBackWithIt() {
        assertThrows(IllegalTransactionStateException.class, () -> outbox.enqueue(event));
        newTransaction().executeWithoutResult(tx -> {
            outbox.enqueue(event);
            assertEquals(1, eventCount());
            tx.setRollbackOnly();
        });
        assertEquals(0, eventCount());
        persistEvent();
        assertEquals(1, eventCount());
    }

    @Test
    void competingWorkersClaimOneRowOnlyOnce() throws Exception {
        persistEvent();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        java.util.concurrent.Callable<Boolean> claim = () -> {
            ready.countDown();
            awaitSignal(start);
            return outbox.claim().isPresent();
        };
        var first = workers.submit(claim);
        var second = workers.submit(claim);
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        start.countDown();
        assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        assertTrue(outbox.claim().isEmpty());
    }

    @Test
    void restartRecoversExpiredLeaseWithSameBytesAndFencesStaleClaim() {
        persistEvent();
        var first = outbox.claim().orElseThrow();
        assertTrue(outbox.claim().isEmpty());
        makeDue();
        var recovered = outbox.claim().orElseThrow();
        assertEquals(eventId.toString(), recovered.eventId());
        assertArrayEquals(first.body(), recovered.body());
        assertEquals(2, recovered.attempt());
        assertNotEquals(first.token(), recovered.token());
        assertFalse(outbox.published(first));
        assertTrue(outbox.published(recovered));
        assertEquals("PUBLISHED", state());
        assertTrue(outbox.claim().isEmpty());
    }

    @Test
    void retriesWithBackoffThenFailsAndCanBeRequeuedWithTheSameEvent() {
        persistEvent();
        var first = outbox.claim().orElseThrow();
        assertTrue(outbox.retry(first, Outcome.NACK));
        assertEquals("READY", state());
        assertTrue(outbox.claim().isEmpty());
        assertEquals("NACK", jdbc.queryForObject("""
                SELECT last_failure FROM billing_notification_outbox WHERE event_id = ?
                """, String.class, eventId.toString()));
        makeDue();
        var retry = outbox.claim().orElseThrow();
        assertEquals(first.eventId(), retry.eventId());
        assertArrayEquals(first.body(), retry.body());
        assertEquals(2, retry.attempt());
        assertTrue(outbox.retry(retry, Outcome.UNROUTABLE));
        jdbc.update("UPDATE billing_notification_outbox SET attempts = 7 WHERE event_id = ?", eventId.toString());
        makeDue();
        var last = outbox.claim().orElseThrow();
        assertTrue(outbox.retry(last, Outcome.TIMEOUT));
        assertEquals("FAILED", state());
        makeDue();
        assertTrue(outbox.claim().isEmpty());
        assertEquals(1, jdbc.update("""
                UPDATE billing_notification_outbox
                SET status = 'READY', attempts = 0, available_at = UTC_TIMESTAMP(6), last_failure = NULL
                WHERE event_id = ? AND status = 'FAILED'
                """, eventId.toString()));
        var replay = outbox.claim().orElseThrow();
        assertEquals(first.eventId(), replay.eventId());
        assertArrayEquals(first.body(), replay.body());
        assertEquals(1, replay.attempt());
    }

    @Test
    void crashedFinalAttemptBecomesFailedForManualRecovery() {
        persistEvent();
        jdbc.update("UPDATE billing_notification_outbox SET attempts = 7 WHERE event_id = ?", eventId.toString());
        assertEquals(8, outbox.claim().orElseThrow().attempt());
        makeDue();
        assertTrue(outbox.claim().isEmpty());
        assertEquals("FAILED", state());
    }

    @Test
    void rejectsOversizedStoredBody() {
        assertThrows(DataAccessException.class, () -> jdbc.update(
                "INSERT INTO billing_notification_outbox (event_id, body) VALUES (?, ?)",
                eventId.toString(), new byte[16 * 1024 + 1]));
        assertEquals(0, eventCount());
    }

    private void persistEvent() {
        newTransaction().executeWithoutResult(tx -> outbox.enqueue(event));
    }

    private long eventCount() {
        return count("SELECT COUNT(*) FROM billing_notification_outbox WHERE event_id = ?", eventId.toString());
    }

    private void makeDue() {
        jdbc.update("""
                UPDATE billing_notification_outbox SET available_at = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND
                WHERE event_id = ?
                """, eventId.toString());
    }

    private String state() {
        return jdbc.queryForObject("SELECT status FROM billing_notification_outbox WHERE event_id = ?",
                String.class, eventId.toString());
    }
}
