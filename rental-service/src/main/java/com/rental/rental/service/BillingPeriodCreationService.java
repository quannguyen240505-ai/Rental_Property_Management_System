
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

    @Transactional
    public BillingPeriodSnapshot createNextPeriod(
            UUID contractId,
            int periodNumber,
            Long rentAmount,
            Integer termsVersion) {

        if (contractId == null ||
                periodNumber < 2 || periodNumber > 1200 ||
                rentAmount == null || rentAmount < 0 ||
                termsVersion == null || termsVersion < 1) {
            throw badRequest("Invalid billing period parameters");
        }

        RentalContract contract = contracts
                .findByIdForUpdate(contractId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Rental contract not found"));

        access.requireContractAccess(contract);

        if (contract.getStatus() != ContractStatus.ACTIVE) {
            throw conflict("Only ACTIVE contracts can create new periods");
        }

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
            throw conflict("Billing period is outside contract term");
        }

        if (snapshots.findByContract_IdAndPeriodNumber(
                contractId, periodNumber).isPresent()) {
            throw conflict("Billing period already exists");
        }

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
            throw conflict("Invalid previous billing period boundaries");
        }

        Long previousRent = previous.getRentAmount();
        Integer previousVersion = previous.getTermsVersion();

        if (previousRent == null || previousRent < 0 ||
                previousVersion == null || previousVersion < 1) {
            throw conflict("Invalid historical billing terms");
        }


        /*
         * Until approved contract amendments are persisted,
         * new billing periods must retain the previous terms.
         *
         * Do not accept arbitrary rent or termsVersion changes
         * supplied by callers.
         */
        if (!termsVersion.equals(previousVersion)) {
            throw conflict(
                    "Terms version changes require an approved amendment");
        }

        if (!rentAmount.equals(previousRent)) {
            throw conflict(
                    "Rent amount must match the previous approved period");
        }


        BillingPeriodSnapshot snapshot =
                new BillingPeriodSnapshot();

        snapshot.setContract(contract);
        snapshot.setPeriodNumber(periodNumber);
        snapshot.setPeriodStart(start);
        snapshot.setPeriodEndExclusive(end);
        snapshot.setRentAmount(rentAmount);
        snapshot.setTermsVersion(termsVersion);
        snapshot.setOccupancyCertified(false);

        return snapshots.save(snapshot);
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
