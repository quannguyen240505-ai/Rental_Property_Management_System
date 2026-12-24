package com.rental.property.service;

import com.rental.property.dto.PricingContract;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** Durable change intent; recipient resolution and publication are separate stages. */
@Component
public class PricingChangeOutbox {
    private final JdbcTemplate jdbc;

    public PricingChangeOutbox(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(UUID propertyId, PricingContract.Policy previous, PricingContract.Policy current) {
        int inserted = jdbc.update("""
                INSERT INTO pricing_change_outbox
                    (id, property_id, previous_policy_id, policy_id, policy_version,
                     effective_from, change_reason, occurred_at, status)
                VALUES (UNHEX(REPLACE(?, '-', '')), UNHEX(REPLACE(?, '-', '')),
                        UNHEX(REPLACE(?, '-', '')), UNHEX(REPLACE(?, '-', '')),
                        ?, ?, ?, UTC_TIMESTAMP(6), 'PENDING_RECIPIENTS')
                """, UUID.randomUUID().toString(), propertyId.toString(),
                previous == null ? null : previous.policyId().toString(), current.policyId().toString(),
                current.version(), current.effectiveFrom(), current.changeReason());
        if (inserted != 1) throw new IllegalStateException("Pricing change outbox insert failed");
    }
}
