package com.rental.rental.dto;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
public record RentalContractResponse(
        UUID id,
        UUID roomId,
        UUID tenantProfileId,
        String status,
        LocalDate startDate,
        LocalDate endDate,
        Long rentAmount,
        Long depositRequired,
        UUID holdId,
        List<String> applicableFees,
        String applicableFeesStatus,
        Long applicableFeesVersion,
        String applicableFeesFingerprint
) {
    public RentalContractResponse {
        applicableFees = applicableFees == null
                ? null : List.copyOf(applicableFees);
    }
    public RentalContractResponse(
            UUID id,
            UUID roomId,
            UUID tenantProfileId,
            String status,
            LocalDate startDate,
            LocalDate endDate,
            Long rentAmount,
            Long depositRequired,
            UUID holdId
    ) {
        this(id, roomId, tenantProfileId, status,
                startDate, endDate, rentAmount,
                depositRequired, holdId,
                null, "UNSPECIFIED", 0L, null);
    }
    public RentalContractResponse(
            UUID id,
            UUID roomId,
            UUID tenantProfileId,
            String status,
            LocalDate startDate,
            LocalDate endDate,
            Long rentAmount,
            Long depositRequired
    ) {
        this(id, roomId, tenantProfileId, status,
                startDate, endDate, rentAmount,
                depositRequired, null);
    }
}
