package com.rental.rental.dto;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public record ContractBillingContextResponse(
        UUID contractId,
        UUID propertyId,
        UUID roomId,
        UUID tenantUserId,
        String contractStatus,
        LocalDate startDate,
        LocalDate endDate,
        int periodNumber,
        LocalDate periodStart,
        LocalDate periodEndExclusive,
        LocalDate billableUntilExclusive,
        long rentAmount,
        int termsVersion,
        List<OccupancyInterval> occupants
) {
    public record OccupancyInterval(
            UUID occupantId,
            LocalDate occupiedFrom,
            LocalDate occupiedToExclusive
    ) {}
}
