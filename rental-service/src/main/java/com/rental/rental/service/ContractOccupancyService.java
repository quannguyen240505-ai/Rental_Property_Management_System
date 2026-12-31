
package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.ContractOccupancyInterval;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.repository.BillingPeriodSnapshotRepository;
import com.rental.rental.repository.ContractOccupancyIntervalRepository;
import com.rental.rental.repository.RentalContractRepository;
import com.rental.rental.entity.BillingPeriodSnapshot;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;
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


        for (BillingPeriodSnapshot certified :
                snapshots.findByContract_IdAndOccupancyCertifiedTrue(
                        contractId)) {

            LocalDate certifiedStart = certified.getPeriodStart();
            LocalDate certifiedEnd =
                    certified.getPeriodEndExclusive();

            // Missing or invalid certified dates must fail closed.
            if (certifiedStart == null ||
                    certifiedEnd == null ||
                    !certifiedStart.isBefore(certifiedEnd)) {
                throw conflict("Invalid certified billing period");
            }

            // Check [occupiedFrom, occupiedToExclusive)
            // against the certified billing period.
            boolean overlapsCertified =
                    (occupiedToExclusive == null ||
                            certifiedStart.isBefore(
                                    occupiedToExclusive)) &&
                            occupiedFrom.isBefore(certifiedEnd);

            if (overlapsCertified) {
                throw conflict(
                        "Occupancy overlaps a certified billing period");
            }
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


    @Transactional(readOnly = true)
    public List<ContractOccupancyInterval> list(UUID contractId) {
        RentalContract contract = contracts.findById(contractId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Rental contract not found"));
        access.requireContractAccess(contract);
        return occupancy.findByContract_IdOrderByOccupiedFromAsc(contractId);
    }

    @Transactional(readOnly = true)
    public ContractOccupancyInterval read(UUID contractId, UUID intervalId) {
        RentalContract contract = contracts.findById(contractId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Rental contract not found"));
        access.requireContractAccess(contract);
        return findInterval(contractId, intervalId);
    }

    @Transactional
    public ContractOccupancyInterval close(
            UUID contractId,
            UUID intervalId,
            LocalDate occupiedToExclusive) {

        if (contractId == null || intervalId == null ||
                occupiedToExclusive == null) {
            throw badRequest(
                    "Contract ID, interval ID and end date are required");
        }

        RentalContract contract = contracts
                .findByIdForUpdate(contractId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Rental contract not found"));

        access.requireContractAccess(contract);

        if (contract.getStatus() != ContractStatus.ACTIVE) {
            throw conflict(
                    "Only ACTIVE contracts accept occupancy updates");
        }

        ContractOccupancyInterval interval = findInterval(contractId, intervalId);

        if (interval.getOccupiedToExclusive() != null) {
            throw conflict("Occupancy interval is already closed");
        }

        LocalDate occupiedFrom = interval.getOccupiedFrom();

        if (occupiedFrom == null ||
                !occupiedToExclusive.isAfter(occupiedFrom)) {
            throw badRequest(
                    "End date must be after occupancy start");
        }

        if (contract.getEndDate() == null ||
                occupiedToExclusive.isAfter(
                        contract.getEndDate())) {
            throw badRequest(
                    "End date exceeds contract end date");
        }

        // Closing an open interval removes occupancy
        // from [occupiedToExclusive, infinity).
        // This removed portion must not intersect
        // any previously certified billing period.
        for (BillingPeriodSnapshot certified :
                snapshots.findByContract_IdAndOccupancyCertifiedTrue(
                        contractId)) {

            LocalDate start = certified.getPeriodStart();
            LocalDate end = certified.getPeriodEndExclusive();

            if (start == null || end == null ||
                    !start.isBefore(end)) {
                throw conflict("Invalid certified billing period");
            }

            boolean affectsCertified =
                    start.isBefore(contract.getEndDate()) &&
                            end.isAfter(occupiedToExclusive);

            if (affectsCertified) {
                throw conflict(
                        "Cannot modify certified occupancy history");
            }
        }

        interval.setOccupiedToExclusive(occupiedToExclusive);
        return occupancy.save(interval);
    }



    private ContractOccupancyInterval findInterval(UUID contractId, UUID intervalId) {
        return occupancy.findById(intervalId)
                .filter(interval -> interval.getContract() != null
                        && contractId.equals(interval.getContract().getId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Occupancy interval not found"));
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
