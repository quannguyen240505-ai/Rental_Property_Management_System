
package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.ContractOccupancyInterval;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.repository.BillingPeriodSnapshotRepository;
import com.rental.rental.repository.ContractOccupancyIntervalRepository;
import com.rental.rental.repository.RentalContractRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.UUID;

@Service
public class ContractOccupancyService {

    private final RentalContractRepository contracts;
    private final ContractOccupancyIntervalRepository occupancy;
    private final BillingPeriodSnapshotRepository snapshots;
    private final RentalContractAccessService access;

    public ContractOccupancyService(
            RentalContractRepository contracts,
            ContractOccupancyIntervalRepository occupancy,
            BillingPeriodSnapshotRepository snapshots,
            RentalContractAccessService access) {
        this.contracts = contracts;
        this.occupancy = occupancy;
        this.snapshots = snapshots;
        this.access = access;
    }

    @Transactional
    public ContractOccupancyInterval record(
            UUID contractId,
            UUID occupantId,
            boolean primary,
            LocalDate occupiedFrom,
            LocalDate occupiedToExclusive) {

        RentalContract contract = contracts.findByIdForUpdate(contractId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Rental contract not found"));

        access.requireContractAccess(contract);

        if (contract.getStatus() != ContractStatus.ACTIVE) {
            throw conflict("Only ACTIVE contracts accept occupancy records");
        }

        if (occupantId == null || occupiedFrom == null) {
            throw badRequest("Occupant ID and occupiedFrom are required");
        }

        if (contract.getStartDate() == null ||
                contract.getEndDate() == null ||
                occupiedFrom.isBefore(contract.getStartDate()) ||
                !occupiedFrom.isBefore(contract.getEndDate())) {
            throw badRequest("Occupancy start is outside contract term");
        }

        if (occupiedToExclusive != null &&
                (!occupiedToExclusive.isAfter(occupiedFrom) ||
                        occupiedToExclusive.isAfter(contract.getEndDate()))) {
            throw badRequest("Invalid occupancy end date");
        }

        UUID tenantUserId = contract.getTenantProfile() == null
                ? null
                : contract.getTenantProfile().getUserId();

        if (tenantUserId == null) {
            throw conflict("Tenant user identity is missing");
        }

        if (primary != tenantUserId.equals(occupantId)) {
            throw badRequest("Primary occupant must match tenant user ID");
        }

        if (snapshots.existsByContract_IdAndOccupancyCertifiedTrue(
                contractId)) {
            throw conflict(
                    "Certified occupancy history cannot be modified");
        }

        LocalDate newEnd = occupiedToExclusive;

        for (ContractOccupancyInterval existing :
                occupancy.findByContract_IdOrderByOccupiedFromAsc(contractId)) {

            if (!occupantId.equals(existing.getOccupantId())) {
                continue;
            }

            LocalDate oldStart = existing.getOccupiedFrom();
            LocalDate oldEnd = existing.getOccupiedToExclusive();

            if (oldStart == null) {
                throw conflict("Invalid existing occupancy history");
            }

            boolean overlaps =
                    (newEnd == null || oldStart.isBefore(newEnd)) &&
                            (oldEnd == null || occupiedFrom.isBefore(oldEnd));

            if (overlaps) {
                throw conflict(
                        "Overlapping occupancy intervals for occupant");
            }
        }

        ContractOccupancyInterval interval =
                new ContractOccupancyInterval();

        interval.setContract(contract);
        interval.setOccupantId(occupantId);
        interval.setPrimary(primary);
        interval.setOccupiedFrom(occupiedFrom);
        interval.setOccupiedToExclusive(occupiedToExclusive);

        return occupancy.save(interval);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(
                HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(
                HttpStatus.BAD_REQUEST, message);
    }
}
