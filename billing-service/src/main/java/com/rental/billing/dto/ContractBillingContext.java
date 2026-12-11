package com.rental.billing.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Billing representation of Rental's certified ContractBillingContextResponse (24ad3d6). */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ContractBillingContext(
        UUID contractId,
        UUID propertyId,
        UUID roomId,
        UUID tenantUserId,
        String contractStatus,
        LocalDate startDate,
        LocalDate endDate,
        Integer periodNumber,
        LocalDate periodStart,
        LocalDate periodEndExclusive,
        LocalDate billableUntilExclusive,
        Long rentAmount,
        Integer termsVersion,
        List<OccupancyInterval> occupants,
        String contextFingerprint) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record OccupancyInterval(UUID occupantId, LocalDate occupiedFrom, LocalDate occupiedToExclusive) {}
}
