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
        jdbc.update("DELETE i FROM pricing_policy_items i JOIN pricing_policies p ON p.id=i.policy_id WHERE p.property_id=UNHEX(REPLACE(?, '-', ''))", propertyId.toString());
        jdbc.update("DELETE FROM pricing_policies WHERE property_id=UNHEX(REPLACE(?, '-', ''))", propertyId.toString());
        properties.deleteById(propertyId);
    }
    private PricingContract.Update payload(LocalDate date, long amount) {
        return new PricingContract.Update(date,List.of(new PricingContract.ItemInput("ELECTRICITY","ELECTRICITY","Electricity","KWH",BigDecimal.valueOf(amount))));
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
}
