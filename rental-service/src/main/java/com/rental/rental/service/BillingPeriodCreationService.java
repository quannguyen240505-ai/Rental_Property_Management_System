
package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.BillingPeriodSnapshot;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.repository.BillingPeriodSnapshotRepository;
import com.rental.rental.repository.RentalContractRepository;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.UUID;

@Service
public class BillingPeriodCreationService {

    private final RentalContractRepository contracts;
    private final BillingPeriodSnapshotRepository snapshots;
    private final RentalContractAccessService access;

    public BillingPeriodCreationService(
            RentalContractRepository contracts,
            BillingPeriodSnapshotRepository snapshots,
            RentalContractAccessService access) {
        this.contracts = contracts;
        this.snapshots = snapshots;
        this.access = access;
    }

    // Public API: no financial terms supplied by client.
    @Transactional
    public BillingPeriodSnapshot createNextPeriod(
            UUID contractId,
            int periodNumber) {

        validateParameters(contractId, periodNumber);

        RentalContract contract = loadAccessibleContract(contractId);

        return createForLockedContract(
                contract, periodNumber, null, null);
    }

    // Compatibility method: validates supplied terms
    // against the previous persisted snapshot.
    @Transactional
    public BillingPeriodSnapshot createNextPeriod(
            UUID contractId,
            int periodNumber,
            Long rentAmount,
            Integer termsVersion) {

        validateParameters(contractId, periodNumber);

        if (rentAmount == null || rentAmount < 0 ||
                termsVersion == null || termsVersion < 1) {
            throw badRequest("Invalid billing terms");
        }

        RentalContract contract = loadAccessibleContract(contractId);

        return createForLockedContract(
                contract, periodNumber, rentAmount, termsVersion);
    }

    private RentalContract loadAccessibleContract(UUID contractId) {

        RentalContract contract = contracts
                .findByIdForUpdate(contractId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Rental contract not found"));

        access.requireContractAccess(contract);

        return contract;
    }

    private BillingPeriodSnapshot createForLockedContract(
            RentalContract contract,
            int periodNumber,
            Long requestedRent,
            Integer requestedVersion) {

        if (contract.getStatus() != ContractStatus.ACTIVE) {
            throw conflict(
                    "Only ACTIVE contracts can create new periods");
        }

        UUID contractId = contract.getId();
        LocalDate originalStart = contract.getStartDate();
        LocalDate contractEnd = contract.getEndDate();

        if (originalStart == null ||
                contractEnd == null ||
                !originalStart.isBefore(contractEnd)) {
            throw conflict("Invalid contract dates");
        }

        LocalDate start = BillingPeriodCalendar.boundary(
                originalStart, periodNumber - 1L);

        LocalDate end = BillingPeriodCalendar.boundary(
                originalStart, (long) periodNumber);

        if (!start.isBefore(end) ||
                !start.isBefore(contractEnd)) {
            throw conflict(
                    "Billing period is outside contract term");
        }

        // The current period must not already exist.
        if (snapshots.findByContract_IdAndPeriodNumber(
                contractId, periodNumber).isPresent()) {
            throw conflict("Billing period already exists");
        }

        // Only sequential period creation is allowed.
        BillingPeriodSnapshot previous = snapshots
                .findByContract_IdAndPeriodNumber(
                        contractId, periodNumber - 1)
                .orElseThrow(() -> conflict(
                        "Previous billing period is missing"));

        LocalDate expectedPreviousStart =
                BillingPeriodCalendar.boundary(
                        originalStart, periodNumber - 2L);

        if (!expectedPreviousStart.equals(
                previous.getPeriodStart()) ||
                !start.equals(
                        previous.getPeriodEndExclusive())) {
            throw conflict(
                    "Invalid previous billing period boundaries");
        }

        Long approvedRent = previous.getRentAmount();
        Integer approvedVersion = previous.getTermsVersion();

        if (approvedRent == null || approvedRent < 0 ||
                approvedVersion == null || approvedVersion < 1) {
            throw conflict(
                    "Invalid historical billing terms");
        }

        // If terms were explicitly supplied, they must
        // match the previous persisted snapshot.
        if (requestedVersion != null &&
                !requestedVersion.equals(approvedVersion)) {
            throw conflict(
                    "Terms version changes require an approved amendment");
        }

        if (requestedRent != null &&
                !requestedRent.equals(approvedRent)) {
            throw conflict(
                    "Rent amount must match the previous approved period");
        }

        BillingPeriodSnapshot snapshot =
                new BillingPeriodSnapshot();

        snapshot.setContract(contract);
        snapshot.setPeriodNumber(periodNumber);
        snapshot.setPeriodStart(start);
        snapshot.setPeriodEndExclusive(end);

        // Financial terms always come from persisted history.
        snapshot.setRentAmount(approvedRent);
        snapshot.setTermsVersion(approvedVersion);

        snapshot.setOccupancyCertified(false);
        snapshot.captureApplicableFees(contract);

        return snapshots.save(snapshot);
    }

    private static void validateParameters(
            UUID contractId, int periodNumber) {

        if (contractId == null ||
                periodNumber < 2 || periodNumber > 1200) {
            throw badRequest(
                    "Invalid billing period parameters");
        }
    }

    private static ResponseStatusException conflict(
            String message) {
        return new ResponseStatusException(
                HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException badRequest(
            String message) {
        return new ResponseStatusException(
                HttpStatus.BAD_REQUEST, message);
    }
}
