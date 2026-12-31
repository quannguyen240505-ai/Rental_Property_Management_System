
package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.BillingPeriodResponse;
import com.rental.rental.entity.BillingPeriodSnapshot;
import com.rental.rental.entity.CheckoutSettlement;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.repository.CheckoutSettlementRepository;
import org.springframework.web.server.ResponseStatusException;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.BillingPeriodSnapshotRepository;
import com.rental.rental.repository.RentalContractRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

@Service
public class BillingPeriodQueryService {

    private final RentalContractRepository contracts;
    private final BillingPeriodSnapshotRepository snapshots;
    private final RentalContractAccessService access;
    private final CheckoutSettlementRepository settlements;

    public BillingPeriodQueryService(
            RentalContractRepository contracts,
            BillingPeriodSnapshotRepository snapshots,
            RentalContractAccessService access,
            CheckoutSettlementRepository settlements) {
        this.contracts = contracts;
        this.snapshots = snapshots;
        this.access = access;
        this.settlements = settlements;
    }

    @Transactional(readOnly = true)
    public List<BillingPeriodResponse> list(UUID contractId) {

        RentalContract contract = contracts.findById(contractId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Rental contract not found"));

        // Check property scope before exposing billing data.
        access.requireContractAccess(contract);

        CheckoutSettlement checkout = settlements.findByContract_Id(contractId).orElse(null);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));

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
                        period.getOccupancyCertified(),
                        dateBlock(contract, period, checkout, today)
                ))
                .toList();
    }

    private String dateBlock(RentalContract contract, BillingPeriodSnapshot period,
                             CheckoutSettlement checkout, LocalDate today) {
        if (Boolean.TRUE.equals(period.getOccupancyCertified())) return null;
        try {
            OccupancyCertificationService.certificationEnd(contract, period, checkout, today);
            return null;
        } catch (ResponseStatusException ex) {
            return switch (ex.getReason()) {
                case "Billing period has not ended yet" -> "PERIOD_NOT_ENDED";
                case "Billing period has no billable days" -> "NO_BILLABLE_DAYS";
                default -> "INVALID_PERIOD_DATES";
            };
        }
    }
}
