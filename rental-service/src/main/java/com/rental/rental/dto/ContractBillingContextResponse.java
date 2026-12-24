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
        List<OccupancyInterval> occupants,
        String contextFingerprint,
        List<String> applicableFees,
        String applicableFeesStatus,
        Long applicableFeesVersion,
        String applicableFeesFingerprint
) {
    public ContractBillingContextResponse {
        applicableFees = applicableFees == null
                ? null : List.copyOf(applicableFees);
    }
    public record OccupancyInterval(
            UUID occupantId,
            LocalDate occupiedFrom,
            LocalDate occupiedToExclusive
    ) {}
    public ContractBillingContextResponse(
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
            List<OccupancyInterval> occupants,
            String contextFingerprint
    ) {
        this(contractId, propertyId, roomId,
                tenantUserId, contractStatus,
                startDate, endDate, periodNumber,
                periodStart, periodEndExclusive,
                billableUntilExclusive, rentAmount,
                termsVersion, occupants,
                contextFingerprint,
                null, "UNSPECIFIED", 0L, null);
    }
    public ContractBillingContextResponse withFingerprint(
            String fingerprint) {
        return new ContractBillingContextResponse(
                contractId,
                propertyId,
                roomId,
                tenantUserId,
                contractStatus,
                startDate,
                endDate,
                periodNumber,
                periodStart,
                periodEndExclusive,
                billableUntilExclusive,
                rentAmount,
                termsVersion,
                occupants,
                fingerprint,
                applicableFees,
                applicableFeesStatus,
                applicableFeesVersion,
                applicableFeesFingerprint
        );
    }
}
