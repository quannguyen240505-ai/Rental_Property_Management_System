
package com.rental.rental.service;

import com.rental.rental.entity.BillingPeriodSnapshot;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.repository.BillingPeriodSnapshotRepository;
import org.springframework.stereotype.Service;

import java.time.LocalDate;

@Service
public class BillingContextInitializationService {

    private final BillingPeriodSnapshotRepository snapshots;

    public BillingContextInitializationService(
            BillingPeriodSnapshotRepository snapshots) {
        this.snapshots = snapshots;
    }

    public void initializeFirstPeriod(RentalContract contract) {
        if (contract.getId() == null ||
                contract.getStartDate() == null ||
                contract.getEndDate() == null ||
                !contract.getEndDate().isAfter(contract.getStartDate()) ||
                contract.getRentAmount() == null ||
                contract.getRentAmount() < 0) {
            throw new ContractConflictException(
                    "Invalid contract billing terms");
        }

        if (snapshots.findByContract_IdAndPeriodNumber(
                contract.getId(), 1).isPresent()) {
            throw new ContractConflictException(
                    "First billing period already exists");
        }

        LocalDate start = contract.getStartDate();
        LocalDate end = BillingPeriodCalendar.boundary(start, 1);

        BillingPeriodSnapshot snapshot =
                new BillingPeriodSnapshot();

        snapshot.setContract(contract);
        snapshot.setPeriodNumber(1);
        snapshot.setPeriodStart(start);
        snapshot.setPeriodEndExclusive(end);
        snapshot.setRentAmount(contract.getRentAmount());
        snapshot.setTermsVersion(1);

        // Occupancy must be confirmed separately.
        snapshot.setOccupancyCertified(false);
        snapshot.captureApplicableFees(contract);

        snapshots.save(snapshot);
    }
}
