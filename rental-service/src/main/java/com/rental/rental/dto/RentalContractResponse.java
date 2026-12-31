package com.rental.rental.dto;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.rental.rental.entity.RentalContract;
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
        String applicableFeesFingerprint,
        UUID creationRequestId,
        Long version,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        ApplicableFeesPricingSnapshot applicableFeesPricingSnapshot
) {
    public RentalContractResponse(
            UUID id, UUID roomId, UUID tenantProfileId, String status,
            LocalDate startDate, LocalDate endDate, Long rentAmount, Long depositRequired,
            UUID holdId, List<String> applicableFees, String applicableFeesStatus,
            Long applicableFeesVersion, String applicableFeesFingerprint,
            UUID creationRequestId, Long version
    ) {
        this(id, roomId, tenantProfileId, status, startDate, endDate, rentAmount, depositRequired,
                holdId, applicableFees, applicableFeesStatus, applicableFeesVersion,
                applicableFeesFingerprint, creationRequestId, version, null);
    }

    public RentalContractResponse(
            UUID id, UUID roomId, UUID tenantProfileId, String status,
            LocalDate startDate, LocalDate endDate, Long rentAmount, Long depositRequired,
            UUID holdId, List<String> applicableFees, String applicableFeesStatus,
            Long applicableFeesVersion, String applicableFeesFingerprint,
            UUID creationRequestId
    ) {
        this(id, roomId, tenantProfileId, status, startDate, endDate, rentAmount, depositRequired,
                holdId, applicableFees, applicableFeesStatus, applicableFeesVersion,
                applicableFeesFingerprint, creationRequestId, null);
    }

    public RentalContractResponse(
            UUID id, UUID roomId, UUID tenantProfileId, String status,
            LocalDate startDate, LocalDate endDate, Long rentAmount, Long depositRequired,
            UUID holdId, List<String> applicableFees, String applicableFeesStatus,
            Long applicableFeesVersion, String applicableFeesFingerprint
    ) {
        this(id, roomId, tenantProfileId, status, startDate, endDate, rentAmount, depositRequired,
                holdId, applicableFees, applicableFeesStatus, applicableFeesVersion,
                applicableFeesFingerprint, null, null);
    }

    public static RentalContractResponse from(RentalContract contract) {
        return new RentalContractResponse(
                contract.getId(),
                contract.getRoomId(),
                contract.getTenantProfile().getId(),
                contract.getStatus().name(),
                contract.getStartDate(),
                contract.getEndDate(),
                contract.getRentAmount(),
                contract.getDepositRequired(),
                contract.getHoldId(),
                contract.getApplicableFees(),
                contract.getApplicableFeesStatus().name(),
                contract.getApplicableFeesVersion(),
                contract.getApplicableFeesFingerprint(),
                contract.getCreationRequestId(),
                contract.getVersion(),
                contract.getApplicableFeesPricingSnapshot()
        );
    }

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
