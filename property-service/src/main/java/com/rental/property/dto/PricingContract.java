package com.rental.property.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class PricingContract {
    private PricingContract() {}

    public record ItemInput(String chargeCode, String lineType, String description,
                            String unit, BigDecimal unitPrice) {}
    public record Update(LocalDate effectiveFrom, List<ItemInput> items) {}
    public record Item(String chargeCode, String lineType, String description,
                       String unit, Long unitPrice) {}
    public record Policy(UUID policyId, int version, LocalDate effectiveFrom,
                         LocalDate effectiveTo, List<Item> items) {}
    public record Response(UUID propertyId, String currency, List<Policy> policies) {}
}
