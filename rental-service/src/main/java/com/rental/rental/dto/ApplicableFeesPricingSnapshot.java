package com.rental.rental.dto;

import com.rental.rental.dto.PropertyPricingResponse.Item;
import com.rental.rental.dto.PropertyPricingResponse.Policy;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** The selected terms returned by Property at confirmation time. */
public record ApplicableFeesPricingSnapshot(UUID propertyId, String currency, SnapshotPolicy policy) {

    public static ApplicableFeesPricingSnapshot from(UUID propertyId, String currency, Policy policy) {
        var items = policy.items().stream().map(item -> new SnapshotItem(item.chargeCode(), item.lineType(),
                item.description(), item.unit(), item.unitPrice().toString())).toList();
        return new ApplicableFeesPricingSnapshot(propertyId, currency, new SnapshotPolicy(policy.policyId(),
                policy.version(), policy.effectiveFrom(), policy.effectiveTo(), items, policy.changeReason()));
    }

    // Preserve the existing preview and confirmation response's policy field for older clients.
    public Policy toPropertyPolicy() {
        var items = policy.items().stream().map(item -> new Item(item.chargeCode(), item.lineType(),
                item.description(), item.unit(), Long.valueOf(item.unitPrice()))).toList();
        return new Policy(policy.policyId(), policy.version(), policy.effectiveFrom(), policy.effectiveTo(),
                items, policy.changeReason());
    }

    public record SnapshotPolicy(UUID policyId, Integer version, LocalDate effectiveFrom, LocalDate effectiveTo,
                                 List<SnapshotItem> items, String changeReason) {
        public SnapshotPolicy {
            items = List.copyOf(items);
        }
    }

    // Use decimal strings so JSON clients can preserve VND amounts throughout the Long range.
    public record SnapshotItem(String chargeCode, String lineType, String description, String unit, String unitPrice) {}
}
