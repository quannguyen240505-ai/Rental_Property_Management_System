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
        String contextFingerprint,
        List<String> applicableFees,
        String applicableFeesStatus,
        Long applicableFeesVersion,
        String applicableFeesFingerprint) {

    // Existing non-billing consumers can still read historical Rental context.
    public ContractBillingContext(UUID contractId, UUID propertyId, UUID roomId, UUID tenantUserId,
            String contractStatus, LocalDate startDate, LocalDate endDate, Integer periodNumber,
            LocalDate periodStart, LocalDate periodEndExclusive, LocalDate billableUntilExclusive,
            Long rentAmount, Integer termsVersion, List<OccupancyInterval> occupants, String contextFingerprint) {
        this(contractId, propertyId, roomId, tenantUserId, contractStatus, startDate, endDate, periodNumber,
                periodStart, periodEndExclusive, billableUntilExclusive, rentAmount, termsVersion, occupants,
                contextFingerprint, null, null, null, null);
    }

    public ContractBillingContext withApplicableFees(List<String> canonicalFees) {
        return new ContractBillingContext(contractId, propertyId, roomId, tenantUserId, contractStatus, startDate,
                endDate, periodNumber, periodStart, periodEndExclusive, billableUntilExclusive, rentAmount,
                termsVersion, occupants, contextFingerprint, canonicalFees, applicableFeesStatus,
                applicableFeesVersion, applicableFeesFingerprint);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record OccupancyInterval(UUID occupantId, LocalDate occupiedFrom, LocalDate occupiedToExclusive) {}
}
