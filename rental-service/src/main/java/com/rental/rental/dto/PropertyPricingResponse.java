package com.rental.rental.dto;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
public record PropertyPricingResponse(
        UUID propertyId,
        String currency,
        List<Policy> policies
) {
    public record Policy(
            UUID policyId,
            Integer version,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            List<Item> items,
            String changeReason
    ) {}
    public record Item(
            String chargeCode,
            String lineType,
            String description,
            String unit,
            Long unitPrice
    ) {}
}
