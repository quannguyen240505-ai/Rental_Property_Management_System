package com.rental.property.notification;

import com.rental.property.integration.PropertyWorkloadHttp;
import com.rental.property.dto.PricingContract;
import com.rental.property.service.PricingChangeOutbox;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("mysql-it")
class PricingRecipientSnapshotMySqlIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    private TransactionTemplate tx;
    @Autowired PricingChangeOutbox intents;
    @Autowired PricingRecipientSnapshot snapshots;
    @Autowired PricingDeliveryOutbox deliveries;
    private final UUID property = UUID.randomUUID(), prior = UUID.randomUUID(), policy = UUID.randomUUID();
    private final LocalDate date = LocalDate.of(2099, 2, 1);
    private final Instant occurredAt = Instant.parse("2026-12-18T16:59:59.123456Z");
    private boolean fixtureCreated;

    @BeforeEach void fixture() {
        assertEquals("rental_property_test_db", jdbc.queryForObject("SELECT DATABASE()", String.class));
        tx = new TransactionTemplate(transactions);
        // Global queue claims require isolated IT data, never purge unrelated rows.
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM pricing_change_outbox WHERE status IN ('PENDING_RECIPIENTS','RESOLVING') AND available_at <= UTC_TIMESTAMP(6)", Long.class));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM pricing_notification_delivery WHERE status IN ('READY','LEASED') AND available_at <= UTC_TIMESTAMP(6)", Long.class));
        tx.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO properties (id,name,address) VALUES (UNHEX(REPLACE(?, '-', '')), 'Snapshot QA', 'QA')", property.toString());
            for (int v = 1; v <= 2; v++) {
                jdbc.update("""
                        INSERT INTO pricing_policies (id, property_id, version, effective_from, effective_to, created_by)
                        VALUES (UNHEX(REPLACE(?, '-', '')), UNHEX(REPLACE(?, '-', '')), ?, ?, ?, UNHEX(REPLACE(?, '-', '')))
                        """, (v == 1 ? prior : policy).toString(), property.toString(), v,
                        v == 1 ? date.minusMonths(1) : date, v == 1 ? date : null, UUID.randomUUID().toString());
            }
            intents.enqueue(property, new PricingContract.Policy(prior,1,date.minusMonths(1),date,List.of()),
                    new PricingContract.Policy(policy,2,date,null,List.of(),"QA price change"));
            jdbc.update("UPDATE pricing_change_outbox SET occurred_at=? WHERE property_id=UNHEX(REPLACE(?, '-', ''))",
                    LocalDateTime.ofInstant(occurredAt, ZoneOffset.UTC), property.toString());
        });
        fixtureCreated = true;
    }

    @AfterEach void cleanup() {
        if (!fixtureCreated) return;
        tx.executeWithoutResult(status -> {
            jdbc.update("DELETE d FROM pricing_notification_delivery d JOIN pricing_change_outbox o ON d.intent_id=o.id WHERE o.property_id=UNHEX(REPLACE(?, '-', ''))", property.toString());
            jdbc.update("DELETE FROM pricing_change_outbox WHERE property_id=UNHEX(REPLACE(?, '-', ''))", property.toString());
            jdbc.update("DELETE FROM pricing_policies WHERE property_id=UNHEX(REPLACE(?, '-', ''))", property.toString());
            jdbc.update("DELETE FROM properties WHERE id=UNHEX(REPLACE(?, '-', ''))", property.toString());
        });
    }

    private PricingRecipientSnapshot.Claim claim() {
        var c = snapshots.claim().orElseThrow(); assertEquals(property, c.propertyId()); assertEquals(occurredAt, c.occurredAt()); return c;
    }
    private long count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM pricing_notification_delivery d JOIN pricing_change_outbox o ON d.intent_id=o.id WHERE o.property_id=UNHEX(REPLACE(?, '-', ''))", Long.class, property.toString());
    }
    private String state() {
        return jdbc.queryForObject("SELECT status FROM pricing_change_outbox WHERE property_id=UNHEX(REPLACE(?, '-', ''))", String.class, property.toString());
    }
    private void expireRecipientLease() {
        jdbc.update("UPDATE pricing_change_outbox SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE property_id=UNHEX(REPLACE(?, '-', ''))", property.toString());
    }
    @Test void freezesDistinctRecipientsAndRejectsSecondSnapshot() {
        var c = claim(); var a = UUID.randomUUID(); var b = UUID.randomUUID();
        assertTrue(snapshots.complete(c, List.of(a,b,a)));
        assertEquals(2L, count()); assertEquals("RECIPIENTS_RESOLVED", state());
        assertFalse(snapshots.complete(c, List.of(UUID.randomUUID())));
        assertTrue(snapshots.claim().isEmpty());
        var first = deliveries.claim().orElseThrow(); var second = deliveries.claim().orElseThrow();
        assertNotEquals(first.eventId(), second.eventId());
        var mapper = JsonMapper.builder().build();
        var j1 = mapper.readTree(first.body()); var j2 = mapper.readTree(second.body());
        assertEquals(java.util.Set.of(a.toString(), b.toString()), java.util.Set.of(j1.get("recipientUserId").asText(), j2.get("recipientUserId").asText()));
        assertEquals(policy.toString(), j1.get("entityId").asText());
        assertEquals(occurredAt.toString(), j1.get("occurredAt").asText());
        assertTrue(j1.get("payload").get("message").asText().contains(date.toString()));
        assertEquals(first.eventId(), j1.get("eventId").asText());
    }
    @Test void initialPublicationWithRecipientsPersistsOneNoticePerUser() {
        assertTrue(snapshots.complete(claim(), List.of()));
        tx.executeWithoutResult(status -> intents.enqueue(property, null,
                new PricingContract.Policy(prior, 1, date.minusMonths(1), null, List.of())));
        var initial = snapshots.claim().orElseThrow();
        var tenant = UUID.randomUUID();
        assertTrue(snapshots.complete(initial, List.of(tenant, tenant)));
        assertFalse(snapshots.complete(initial, List.of(tenant)));
        assertEquals(1L, count());
        var delivery = deliveries.claim().orElseThrow();
        var event = JsonMapper.builder().build().readTree(delivery.body());
        assertEquals(prior.toString(), event.get("entityId").asText());
        assertEquals(tenant.toString(), event.get("recipientUserId").asText());
        var message = event.get("payload").get("message").asText();
        assertTrue(message.contains(date.minusMonths(1).toString()));
        assertFalse(message.contains("null"));
    }
    @Test void emptyIsResolvedNotRetried() {
        assertTrue(snapshots.complete(claim(), List.of()));
        assertEquals("RECIPIENTS_RESOLVED", state()); assertEquals(0L, count());
        assertTrue(snapshots.claim().isEmpty()); assertTrue(deliveries.claim().isEmpty());
    }
    @Test void lookupFailureIsNotAnEmptySnapshot() {
        var c = claim(); assertTrue(snapshots.retry(c, PricingRecipientSnapshot.Failure.LOOKUP_ERROR));
        assertEquals("PENDING_RECIPIENTS", state()); assertEquals(0L, count());
        assertTrue(snapshots.claim().isEmpty()); expireRecipientLease();
        assertEquals(2, claim().attempt());
    }
    @Test void expiredLookupLeaseFencesStaleWorker() {
        var stale = claim(); expireRecipientLease(); var fresh = claim();
        assertNotEquals(stale.token(), fresh.token());
        assertFalse(snapshots.complete(stale, List.of(UUID.randomUUID())));
        assertFalse(snapshots.retry(stale, PricingRecipientSnapshot.Failure.LOOKUP_ERROR));
        assertTrue(snapshots.complete(fresh, List.of(UUID.randomUUID()))); assertEquals(1L, count());
    }
    @Test void concurrentWorkersClaimOnlyOnce() throws Exception {
        var ready = new CountDownLatch(2); var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Boolean> call = () -> {
                ready.countDown(); if (!start.await(10,TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
                return snapshots.claim().isPresent();
            };
            var a = pool.submit(call); var b = pool.submit(call);
            assertTrue(ready.await(10,TimeUnit.SECONDS)); start.countDown();
            assertNotEquals(a.get(10,TimeUnit.SECONDS), b.get(10,TimeUnit.SECONDS));
        }
    }
    @Test void deliveryRetryAndLeaseRecoveryPreserveBodyAndEventId() {
        assertTrue(snapshots.complete(claim(), List.of(UUID.randomUUID())));
        var first = deliveries.claim().orElseThrow();
        assertTrue(deliveries.retry(first, PricingNotificationPublisher.Outcome.UNROUTABLE));
        assertTrue(deliveries.claim().isEmpty());
        jdbc.update("UPDATE pricing_notification_delivery SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE event_id=?", first.eventId());
        var second = deliveries.claim().orElseThrow();
        assertEquals(first.eventId(),second.eventId()); assertArrayEquals(first.body(),second.body());
        jdbc.update("UPDATE pricing_notification_delivery SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE event_id=?", first.eventId());
        var third = deliveries.claim().orElseThrow();
        assertFalse(deliveries.published(second)); assertFalse(deliveries.retry(second, PricingNotificationPublisher.Outcome.NACK));
        assertArrayEquals(first.body(),third.body()); assertTrue(deliveries.published(third));
        assertTrue(deliveries.claim().isEmpty());
    }
    @Test void nullRecipientResponseCannotCompleteSnapshot() {
        var c = claim(); assertThrows(NullPointerException.class, () -> snapshots.complete(c,null));
        assertEquals("RESOLVING", state()); assertEquals(0L,count());
    }
    @Test void snapshotRollsBackAllNewChildrenWhenOneInsertFails() {
        var c = claim();
        var a = UUID.fromString("00000000-0000-0000-0000-000000000001");
        var b = UUID.fromString("00000000-0000-0000-0000-000000000002");
        // Deliberately seed an inconsistent row to force a real unique constraint violation.
        jdbc.update("""
                INSERT INTO pricing_notification_delivery (event_id,intent_id,recipient_user_id,body)
                VALUES (?,UNHEX(REPLACE(?, '-', '')),UNHEX(REPLACE(?, '-', '')),?)
                """, UUID.randomUUID().toString(),c.intentId().toString(),b.toString(),new byte[]{1});
        assertThrows(org.springframework.dao.DataAccessException.class, () -> snapshots.complete(c,List.of(a,b)));
        assertEquals(1L,count()); assertEquals("RESOLVING",state());
    }
    @Test void exhaustedLookupAndDeliveryLeasesBecomeFailed() {
        jdbc.update("UPDATE pricing_change_outbox SET attempts=7 WHERE property_id=UNHEX(REPLACE(?, '-', ''))",property.toString());
        var c = claim(); assertEquals(8,c.attempt());
        assertTrue(snapshots.retry(c,PricingRecipientSnapshot.Failure.LOOKUP_ERROR));
        assertEquals("RECIPIENTS_FAILED",state()); assertTrue(snapshots.claim().isEmpty());
        // Explicit test-only reset to exercise the independent delivery budget.
        jdbc.update("UPDATE pricing_change_outbox SET status='PENDING_RECIPIENTS',attempts=0,available_at=UTC_TIMESTAMP(6) WHERE property_id=UNHEX(REPLACE(?, '-', ''))",property.toString());
        assertTrue(snapshots.complete(claim(),List.of(UUID.randomUUID())));
        jdbc.update("UPDATE pricing_notification_delivery SET attempts=7 WHERE intent_id=UNHEX(REPLACE(?, '-', ''))",c.intentId().toString());
        var delivery = deliveries.claim().orElseThrow(); assertEquals(8,delivery.attempt());
        jdbc.update("UPDATE pricing_notification_delivery SET available_at=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE event_id=?",delivery.eventId());
        assertTrue(deliveries.claim().isEmpty());
        assertEquals("FAILED",jdbc.queryForObject("SELECT status FROM pricing_notification_delivery WHERE event_id=?",String.class,delivery.eventId()));
        assertFalse(deliveries.published(delivery));
    }
    @Test void workerResolvesRealSnapshotOutsideDatabaseTransaction() {
        var lookup = org.mockito.Mockito.mock(PropertyRecipientLookup.class);
        var tenant = UUID.randomUUID();
        org.mockito.Mockito.when(lookup.tenants(property, occurredAt)).thenAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals("RESOLVING", state());
            return List.of(tenant, tenant);
        });
        var worker = new PricingRecipientWorker(snapshots, lookup);
        assertEquals(PricingRecipientWorker.Result.RESOLVED, worker.resolveOne());
        assertEquals("RECIPIENTS_RESOLVED", state());
        assertEquals(1L, count());
        var delivery = deliveries.claim().orElseThrow();
        assertEquals(tenant.toString(), JsonMapper.builder().build().readTree(delivery.body())
                .get("recipientUserId").asText());
        assertEquals(PricingRecipientWorker.Result.NO_WORK, worker.resolveOne());
        org.mockito.Mockito.verify(lookup).tenants(property, occurredAt);
        org.mockito.Mockito.verifyNoMoreInteractions(lookup);
    }

    @Test void workerRetriesOutageWithoutCreatingDeliveryThenResolves() {
        var lookup = org.mockito.Mockito.mock(PropertyRecipientLookup.class);
        var tenant = UUID.randomUUID();
        org.mockito.Mockito.when(lookup.tenants(property, occurredAt))
                .thenThrow(new PropertyWorkloadHttp.Failure("LOOKUP_HTTP_503"))
                .thenReturn(List.of(tenant));
        var worker = new PricingRecipientWorker(snapshots, lookup);
        assertEquals(PricingRecipientWorker.Result.FAILURE_RECORDED, worker.resolveOne());
        assertEquals("PENDING_RECIPIENTS", state());
        assertEquals(0L, count());
        assertEquals(PricingRecipientWorker.Result.NO_WORK, worker.resolveOne());
        expireRecipientLease(); // Force retry due in this isolated fixture only.
        assertEquals(PricingRecipientWorker.Result.RESOLVED, worker.resolveOne());
        assertEquals("RECIPIENTS_RESOLVED", state());
        assertEquals(1L, count());
        assertEquals(2, jdbc.queryForObject("SELECT attempts FROM pricing_change_outbox WHERE property_id=UNHEX(REPLACE(?, '-', ''))", Integer.class, property.toString()));
    }
}
