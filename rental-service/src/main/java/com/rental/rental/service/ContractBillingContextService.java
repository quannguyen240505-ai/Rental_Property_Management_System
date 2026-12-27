package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.ContractBillingContextResponse;
import com.rental.rental.entity.*;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.*;

/** Read-only financial context: never synthesize missing historical prices or occupants. */
@Service
public class ContractBillingContextService {
    private final RentalContractRepository contracts;
    private final BillingPeriodSnapshotRepository periods;
    private final ContractOccupancyIntervalRepository occupancy;
    private final CheckoutSettlementRepository settlements;
    private final RentalContractAccessService access;
    private final BillingContextRoomClient rooms;

    public ContractBillingContextService(
            RentalContractRepository contracts,
            BillingPeriodSnapshotRepository periods,
            ContractOccupancyIntervalRepository occupancy,
            CheckoutSettlementRepository settlements,
            RentalContractAccessService access,
            BillingContextRoomClient rooms) {
        this.contracts = contracts;
        this.periods = periods;
        this.occupancy = occupancy;
        this.settlements = settlements;
        this.access = access;
        this.rooms = rooms;
    }

    @Transactional(readOnly = true)
    public ContractBillingContextResponse get(UUID contractId, int periodNumber) {
        if (periodNumber < 1 || periodNumber > 1200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "periodNumber must be 1..1200");
        }
        RentalContract contract = contracts.findById(contractId)
                .orElseThrow(() -> new ResourceNotFoundException("Rental contract not found"));
        access.requireContractAccess(contract); // verifies OWNER/STAFF scope with Property Service
        UUID propertyId = rooms.verifiedPropertyId(contract.getRoomId());
        if (contract.getTenantProfile() == null || contract.getTenantProfile().getUserId() == null) {
            throw missing("Tenant user identity is missing");
        }
        if (contract.getStartDate() == null || contract.getEndDate() == null || contract.getStatus() == null) {
            throw missing("Contract dates or status are missing");
        }
        if (contract.getStatus() == ContractStatus.DRAFT || contract.getStatus() == ContractStatus.CANCELLED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Contract is not billable");
        }

        BillingPeriodSnapshot snapshot = periods
                .findByContract_IdAndPeriodNumber(contractId, periodNumber)
                .orElseThrow(() -> missing(
                        "Historical billing terms are missing for period " + periodNumber));

// Historical billing dates must come from the persisted snapshot.
// Never recalculate or fabricate missing dates.
        LocalDate periodStart = snapshot.getPeriodStart();
        LocalDate periodEndExclusive = snapshot.getPeriodEndExclusive();

        if (periodStart == null || periodEndExclusive == null) {
            throw missing("Historical billing period dates are missing");
        }

        if (!periodStart.isBefore(periodEndExclusive)) {
            throw missing("Invalid historical billing period dates");
        }

        if (periodStart.isBefore(contract.getStartDate())) {
            throw missing("Billing period starts before contract start date");
        }

        if (!periodStart.isBefore(contract.getEndDate())) {
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Billing period is outside contract term");
        }

        if (snapshot.getRentAmount() == null || snapshot.getRentAmount() < 0
                || snapshot.getTermsVersion() == null || snapshot.getTermsVersion() < 1) {
            throw missing("Invalid historical billing terms");
        }
        if (!Boolean.TRUE.equals(snapshot.getOccupancyCertified())) {
            throw missing("Occupancy history is not certified for this period");
        }

        // All boundaries are exclusive. The checkout date is included only if used.
        LocalDate billableUntil = min(periodEndExclusive, contract.getEndDate());
        Optional<CheckoutSettlement> settlement = settlements.findByContract_Id(contractId);
        if (settlement.isPresent()) {
            CheckoutSettlement checkout = settlement.get();
            LocalDate checkoutDate = checkout.getCheckoutDate();
            if (checkoutDate == null) {
                throw missing("Checkout date is missing");
            }
            if (checkoutDate.isBefore(periodEndExclusive)) {
                Boolean usedOnCheckoutDate = checkout.getUsedRoomOnCheckoutDate();
                if (usedOnCheckoutDate == null) {
                    throw missing("Checkout day usage is unknown");
                }
                LocalDate checkoutEndExclusive = CheckoutBillingCutoff.effectiveEnd(
                        checkoutDate, usedOnCheckoutDate, contract.getEndDate());
                billableUntil = min(billableUntil, checkoutEndExclusive);
            }
        }
        if (!billableUntil.isAfter(periodStart)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Billing period has no billable days");
        }
        List<ContractOccupancyInterval> history = occupancy.findByContract_IdOrderByOccupiedFromAsc(contractId);
        if (history.isEmpty()) {
            throw missing("Occupancy history is missing");
        }
        Map<UUID, List<ContractOccupancyInterval>> byOccupant = new HashMap<>();
        boolean hasPrimary = false;
        for (ContractOccupancyInterval interval : history) {
            if (interval.getOccupantId() == null || interval.getOccupiedFrom() == null
                    || interval.getPrimary() == null || (interval.getOccupiedToExclusive() != null
                    && !interval.getOccupiedToExclusive().isAfter(interval.getOccupiedFrom()))) {
                throw missing("Invalid occupancy interval");
            }
            hasPrimary |= Boolean.TRUE.equals(interval.getPrimary());
            byOccupant.computeIfAbsent(interval.getOccupantId(), ignored -> new ArrayList<>()).add(interval);
        }
        if (!hasPrimary) {
            throw missing("Primary tenant occupancy history is missing");
        }
        for (List<ContractOccupancyInterval> intervals : byOccupant.values()) {
            intervals.sort(Comparator.comparing(ContractOccupancyInterval::getOccupiedFrom));
            LocalDate prevEnd = null;
            for (int i = 0; i < intervals.size(); i++) {
                ContractOccupancyInterval current = intervals.get(i);
                if (i > 0 && (prevEnd == null || current.getOccupiedFrom().isBefore(prevEnd))) {
                    throw missing("Overlapping occupancy intervals for an occupant");
                }
                prevEnd = current.getOccupiedToExclusive();
            }
        }
        List<ContractBillingContextResponse.OccupancyInterval> relevant = new ArrayList<>();
        for (ContractOccupancyInterval interval : history) {
            LocalDate from = max(periodStart, interval.getOccupiedFrom());
            LocalDate to = interval.getOccupiedToExclusive() == null
                    ? billableUntil : min(billableUntil, interval.getOccupiedToExclusive());
            if (from.isBefore(to)) {
                relevant.add(new ContractBillingContextResponse.OccupancyInterval(
                        interval.getOccupantId(), from, to));
            }
        }
        if (relevant.isEmpty()) {
            throw missing("No certified occupancy intervals overlap the billing period");
        }

        ContractBillingContextResponse response =
                new ContractBillingContextResponse(
                        contract.getId(),
                        propertyId,
                        contract.getRoomId(),
                        contract.getTenantProfile().getUserId(),
                        contract.getStatus().name(),
                        contract.getStartDate(),
                        contract.getEndDate(),
                        periodNumber,
                        periodStart,
                        periodEndExclusive,
                        billableUntil,
                        snapshot.getRentAmount(),
                        snapshot.getTermsVersion(),
                        List.copyOf(relevant),
                        null,
                        snapshot.getApplicableFees(),
                        snapshot.getApplicableFeesStatus().name(),
                        snapshot.getApplicableFeesVersion(),
                        snapshot.getApplicableFeesFingerprint()
                );

        return response.withFingerprint(
                BillingContextFingerprint.compute(response)
        );
    }

    private static ResponseStatusException missing(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
    private static LocalDate min(LocalDate a, LocalDate b) { return a.isBefore(b) ? a : b; }
    private static LocalDate max(LocalDate a, LocalDate b) { return a.isAfter(b) ? a : b; }
}
