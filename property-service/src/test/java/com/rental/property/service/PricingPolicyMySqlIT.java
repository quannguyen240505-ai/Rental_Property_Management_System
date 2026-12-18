package com.rental.property.service;

import com.rental.property.dto.PricingContract;
import com.rental.property.entity.Property;
import com.rental.property.repository.PropertyRepository;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("mysql-it")
class PricingPolicyMySqlIT {
    @Autowired PricingPolicyService pricing;
    @Autowired PropertyRepository properties;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    private UUID propertyId;
    private final UUID actor = UUID.randomUUID();
    private final LocalDate first = LocalDate.of(2099,1,1), second = first.plusMonths(1);
    @BeforeEach void setup() {
        assertEquals("rental_property_test_db", jdbc.queryForObject("SELECT DATABASE()",String.class));
        Property p = new Property(); p.setName("Pricing QA"); p.setAddress("Integration Test Only");
        propertyId = properties.saveAndFlush(p).getId();
    }
    @AfterEach void cleanup() {
        if (propertyId == null) return;
        jdbc.update("DELETE FROM pricing_change_outbox WHERE property_id=UNHEX(REPLACE(?, '-', ''))", propertyId.toString());
        jdbc.update("DELETE i FROM pricing_policy_items i JOIN pricing_policies p ON p.id=i.policy_id WHERE p.property_id=UNHEX(REPLACE(?, '-', ''))", propertyId.toString());
        jdbc.update("DELETE FROM pricing_policies WHERE property_id=UNHEX(REPLACE(?, '-', ''))", propertyId.toString());
        properties.deleteById(propertyId);
    }
    private PricingContract.Update payload(LocalDate date, long amount) {
        return new PricingContract.Update(date,List.of(new PricingContract.ItemInput("ELECTRICITY","ELECTRICITY","Electricity","KWH",BigDecimal.valueOf(amount))), "Pricing QA");
    }
    @Test void versionHistoryAndExclusiveBoundaries() {
        assertTrue(pricing.read(propertyId,first,second).policies().isEmpty());
        var one = pricing.publish(propertyId,actor,payload(first,3500));
        var two = pricing.publish(propertyId,actor,payload(second,0));
        assertNotNull(one.policyId()); assertNotEquals(one.policyId(),two.policyId());
        var old = pricing.read(propertyId,first,second).policies().getFirst();
        assertEquals(one.policyId(),old.policyId()); assertEquals(second,old.effectiveTo()); assertEquals(3500L,old.items().getFirst().unitPrice());
        var newer = pricing.read(propertyId,second,second.plusMonths(1)).policies();
        assertEquals(1,newer.size()); assertEquals(0L,newer.getFirst().items().getFirst().unitPrice());
        assertEquals(2,pricing.read(propertyId,first,second.plusMonths(1)).policies().size());
        assertTrue(pricing.read(propertyId,first.minusMonths(1),first).policies().isEmpty());
    }
    @Test void concurrentFirstVersionDifferentPricesOneConflict() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2); var go = new CountDownLatch(1);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (long amount : new long[]{3500,4000}) results.add(executor.submit(() -> {
                ready.countDown(); if (!go.await(10,TimeUnit.SECONDS)) throw new AssertionError("Start timeout");
                try { pricing.publish(propertyId,actor,payload(first,amount)); return 200; }
                catch (ResponseStatusException e) { return e.getStatusCode().value(); }
            }));
            assertTrue(ready.await(10,TimeUnit.SECONDS)); go.countDown();
            var statuses = List.of(results.get(0).get(30,TimeUnit.SECONDS),results.get(1).get(30,TimeUnit.SECONDS));
            assertTrue(statuses.contains(200)); assertTrue(statuses.contains(409));
            assertEquals(1,pricing.read(propertyId,first,second).policies().size());
        } finally { go.countDown(); executor.shutdownNow(); executor.awaitTermination(10,TimeUnit.SECONDS); }
    }

    @Test void combinedFeeAndReasonPersistAndPeriodStartSelectsOneVersion() {
        var one = pricing.publish(propertyId, actor, payload(first, 3500));
        var cutover = first.plusDays(14);
        var two = pricing.publish(propertyId, actor, new PricingContract.Update(cutover, List.of(
                new PricingContract.ItemInput("INTERNET_WASTE", "SERVICE_FEE", "Internet and waste", "PERSON_MONTH", BigDecimal.valueOf(50000)),
                new PricingContract.ItemInput("PARKING", "SERVICE_FEE", "Parking", "ROOM_MONTH", BigDecimal.ZERO)), "Combine fees"));
        var before = pricing.read(propertyId, cutover.minusDays(1), cutover).policies();
        assertEquals(1, before.size()); assertEquals(one.policyId(), before.getFirst().policyId());
        var after = pricing.read(propertyId, cutover, cutover.plusDays(1)).policies();
        assertEquals(1, after.size()); assertEquals(two.policyId(), after.getFirst().policyId());
        assertEquals("Combine fees", after.getFirst().changeReason());
        assertEquals("PERSON_MONTH", after.getFirst().items().getFirst().unit());
        assertEquals(50000L, after.getFirst().items().getFirst().unitPrice());
        assertEquals(0L, after.getFirst().items().getLast().unitPrice());
    }
    @Test void defaultPersistsAndRetryDoesNotCreateAnotherVersion() {
        var initial = pricing.publish(propertyId, actor, payload(first, 3500));
        var replay = pricing.publish(propertyId, actor, payload(first, 3500));
        assertEquals(initial.policyId(), replay.policyId());
        var stored = pricing.read(propertyId, first, first.plusDays(1)).policies();
        assertEquals(1, stored.size());
        var charge = stored.getFirst().items().stream()
                .filter(i -> i.chargeCode().equals("INTERNET_WASTE")).findFirst().orElseThrow();
        assertEquals(50_000L, charge.unitPrice());
        assertEquals("PERSON_MONTH", charge.unit());
        var updated = pricing.publish(propertyId, actor, new PricingContract.Update(second, List.of(
                new PricingContract.ItemInput("INTERNET_WASTE", "SERVICE_FEE", "Internet and waste", "PERSON_MONTH", BigDecimal.valueOf(65_000))), "Supplier rate"));
        assertEquals(65_000L, updated.items().getFirst().unitPrice());
        assertEquals(50_000L, pricing.read(propertyId, first, first.plusDays(1)).policies().getFirst().items().stream()
                .filter(i -> i.chargeCode().equals("INTERNET_WASTE")).findFirst().orElseThrow().unitPrice());
    }
    private long outboxCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM pricing_change_outbox WHERE property_id=UNHEX(REPLACE(?, '-', ''))", Long.class, propertyId.toString());
    }

    @Test void initialPublicationWithOptionalReasonPersistsIntentAtomicallyAndReplayDoesNotDuplicate() {
        var request = new PricingContract.Update(first, payload(first, 3500).items());
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
        tx.executeWithoutResult(status -> {
            pricing.publish(propertyId, actor, request);
            assertEquals(1L, outboxCount());
            status.setRollbackOnly();
        });
        assertEquals(0L, outboxCount());
        assertTrue(pricing.read(propertyId, first, second).policies().isEmpty());
        var policy = pricing.publish(propertyId, actor, request);
        var row = jdbc.queryForMap("""
                SELECT previous_policy_id, change_reason, policy_version, status
                FROM pricing_change_outbox WHERE property_id=UNHEX(REPLACE(?, '-', ''))
                """, propertyId.toString());
        assertNull(row.get("previous_policy_id"));
        assertNull(row.get("change_reason"));
        assertEquals(1, ((Number) row.get("policy_version")).intValue());
        assertEquals("PENDING_RECIPIENTS", row.get("status"));
        assertEquals(policy.policyId(), pricing.publish(propertyId, actor, request).policyId());
        assertEquals(1L, outboxCount());
    }

    @Test void priceChangePersistsIntentAndReplayDoesNotDuplicate() {
        var previous = pricing.publish(propertyId, actor, payload(first, 3500));
        assertEquals(1L, outboxCount());
        var current = pricing.publish(propertyId, actor, payload(second, 4000));
        assertEquals(2L, outboxCount());
        var row = jdbc.queryForMap("""
                SELECT LOWER(HEX(previous_policy_id)) AS previous_id, LOWER(HEX(policy_id)) AS current_id,
                       policy_version, effective_from, change_reason, status
                FROM pricing_change_outbox WHERE property_id=UNHEX(REPLACE(?, '-', '')) AND policy_version=2
                """, propertyId.toString());
        assertEquals(previous.policyId().toString().replace("-", ""), row.get("previous_id"));
        assertEquals(current.policyId().toString().replace("-", ""), row.get("current_id"));
        assertEquals(2, ((Number) row.get("policy_version")).intValue());
        assertEquals(second.toString(), row.get("effective_from").toString());
        assertEquals("Pricing QA", row.get("change_reason"));
        assertEquals("PENDING_RECIPIENTS", row.get("status"));
        assertEquals(current.policyId(), pricing.publish(propertyId, actor, payload(second, 4000)).policyId());
        assertEquals(2L, outboxCount());
    }

    @Test void outerRollbackRemovesIntentAndRestoresPreviousValidity() {
        var previous = pricing.publish(propertyId, actor, payload(first, 3500));
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.executeWithoutResult(status -> {
            pricing.publish(propertyId, actor, payload(second, 4000));
            assertEquals(2L, outboxCount());
            status.setRollbackOnly();
        });
        assertEquals(1L, outboxCount());
        var history = pricing.read(propertyId, first, second.plusDays(1)).policies();
        assertEquals(1, history.size());
        assertEquals(previous.policyId(), history.getFirst().policyId());
        assertNull(history.getFirst().effectiveTo());
    }
}
