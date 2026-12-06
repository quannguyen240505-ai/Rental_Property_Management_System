package com.rental.property.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class PricingContract {
    private PricingContract() {}

    public record ItemInput(String chargeCode, String lineType, String description,
                            String unit, BigDecimal unitPrice) {}
    public record Update(LocalDate effectiveFrom, List<ItemInput> items, String changeReason) {
        public Update(LocalDate effectiveFrom, List<ItemInput> items) {
            this(effectiveFrom, items, null);
        }
    }
    public record Item(String chargeCode, String lineType, String description,
                       String unit, Long unitPrice) {}
    public record Policy(UUID policyId, int version, LocalDate effectiveFrom,
                         LocalDate effectiveTo, List<Item> items, String changeReason) {
        public Policy(UUID policyId, int version, LocalDate effectiveFrom,
                      LocalDate effectiveTo, List<Item> items) {
            this(policyId, version, effectiveFrom, effectiveTo, items, null);
        }
    }
    public record Response(UUID propertyId, String currency, List<Policy> policies) {}
}
