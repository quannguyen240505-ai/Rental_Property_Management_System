
package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.BillingPeriodResponse;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.BillingPeriodSnapshotRepository;
import com.rental.rental.repository.RentalContractRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
public class BillingPeriodQueryService {

    private final RentalContractRepository contracts;
    private final BillingPeriodSnapshotRepository snapshots;
    private final RentalContractAccessService access;

    public BillingPeriodQueryService(
            RentalContractRepository contracts,
            BillingPeriodSnapshotRepository snapshots,
            RentalContractAccessService access) {
        this.contracts = contracts;
        this.snapshots = snapshots;
        this.access = access;
    }

    @Transactional(readOnly = true)
    public List<BillingPeriodResponse> list(UUID contractId) {

        RentalContract contract = contracts.findById(contractId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Rental contract not found"));

        // Check property scope before exposing billing data.
        access.requireContractAccess(contract);

        return snapshots
                .findByContract_IdOrderByPeriodNumberAsc(contractId)
                .stream()
                .map(period -> new BillingPeriodResponse(
                        contractId,
                        period.getPeriodNumber(),
                        period.getPeriodStart(),
                        period.getPeriodEndExclusive(),
                        period.getRentAmount(),
                        period.getTermsVersion(),
                        period.getOccupancyCertified()
                ))
                .toList();
    }
}
