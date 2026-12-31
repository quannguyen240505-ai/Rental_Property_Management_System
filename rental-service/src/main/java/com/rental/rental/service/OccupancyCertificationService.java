
package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.*;
import com.rental.rental.repository.*;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDate;
import java.util.*;
import java.time.Clock;
import java.time.LocalDateTime;


@Service
public class OccupancyCertificationService {

    private final RentalContractRepository contracts;
    private final BillingPeriodSnapshotRepository snapshots;
    private final ContractOccupancyIntervalRepository occupancy;
    private final RentalContractAccessService access;
    private final Clock clock;
    private final CheckoutSettlementRepository settlements;


    @Autowired
    public OccupancyCertificationService(
            RentalContractRepository contracts,
            BillingPeriodSnapshotRepository snapshots,
            ContractOccupancyIntervalRepository occupancy,
            RentalContractAccessService access,
            CheckoutSettlementRepository settlements) {
        this(contracts, snapshots, occupancy, access, settlements,
                Clock.system(java.time.ZoneId.of("Asia/Ho_Chi_Minh")));
    }

    // Constructor cho phép cố định thời gian khi test.
    OccupancyCertificationService(
            RentalContractRepository contracts,
            BillingPeriodSnapshotRepository snapshots,
            ContractOccupancyIntervalRepository occupancy,
            RentalContractAccessService access,
            CheckoutSettlementRepository settlements,
            Clock clock) {

        this.contracts = contracts;
        this.snapshots = snapshots;
        this.occupancy = occupancy;
        this.access = access;
        this.clock = clock;
        this.settlements = settlements;
    }

    @Transactional
    public BillingPeriodSnapshot certify(
            UUID contractId,
            int periodNumber,
            boolean confirmed,
            String certificationNote) {

        if (periodNumber < 1 || periodNumber > 1200) {
            throw badRequest("Invalid period number");
        }

        if (!confirmed) {
            throw badRequest(
                    "Explicit occupancy confirmation is required");
        }


        if (certificationNote == null ||
                certificationNote.isBlank() ||
                certificationNote.length() > 1000) {
            throw badRequest(
                    "Certification note is required (1..1000 characters)");
        }

        String verifiedNote = certificationNote.trim();


        RentalContract contract = contracts
                .findByIdForUpdate(contractId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Rental contract not found"));

        access.requireContractAccess(contract);

        if (contract.getStatus() != ContractStatus.ACTIVE &&
                contract.getStatus() != ContractStatus.ENDED) {
            throw conflict("Contract is not eligible");
        }

        BillingPeriodSnapshot snapshot = snapshots
                .findByContract_IdAndPeriodNumber(
                        contractId, periodNumber)
                .orElseThrow(() -> conflict(
                        "Billing period snapshot is missing"));

        if (Boolean.TRUE.equals(
                snapshot.getOccupancyCertified())) {
            throw conflict("Period is already certified");
        }

        LocalDate start = snapshot.getPeriodStart();
        CheckoutSettlement checkout = settlements.findByContract_Id(contractId).orElse(null);
        LocalDate effectiveEnd = certificationEnd(contract, snapshot, checkout, LocalDate.now(clock));

        UUID tenantId = contract.getTenantProfile() == null
                ? null
                : contract.getTenantProfile().getUserId();

        if (tenantId == null) {
            throw conflict("Primary tenant identity is missing");
        }

        List<ContractOccupancyInterval> history =
                occupancy.findByContract_IdOrderByOccupiedFromAsc(
                        contractId);

        if (history.isEmpty()) {
            throw conflict("Occupancy history is missing");
        }

        Map<UUID, List<ContractOccupancyInterval>> byOccupant =
                new HashMap<>();

        boolean primaryInPeriod = false;
        boolean anyOccupantInPeriod = false;

        for (ContractOccupancyInterval interval : history) {

            UUID occupantId = interval.getOccupantId();
            LocalDate from = interval.getOccupiedFrom();
            LocalDate to = interval.getOccupiedToExclusive();

            if (occupantId == null ||
                    interval.getPrimary() == null ||
                    from == null ||
                    (to != null && !from.isBefore(to))) {
                throw conflict("Invalid occupancy history");
            }

            if (Boolean.TRUE.equals(interval.getPrimary())
                    != tenantId.equals(occupantId)) {
                throw conflict("Invalid primary occupant identity");
            }

            byOccupant.computeIfAbsent(
                    occupantId, key -> new ArrayList<>()
            ).add(interval);

            boolean overlaps =
                    from.isBefore(effectiveEnd) &&
                            (to == null || to.isAfter(start));

            if (overlaps) {
                anyOccupantInPeriod = true;

                if (Boolean.TRUE.equals(interval.getPrimary())) {
                    primaryInPeriod = true;
                }
            }
        }

        if (!primaryInPeriod || !anyOccupantInPeriod) {
            throw conflict(
                    "Primary tenant occupancy is missing for period");
        }

        // Reject overlapping histories for the same occupant.
        for (List<ContractOccupancyInterval> intervals :
                byOccupant.values()) {

            intervals.sort(Comparator.comparing(
                    ContractOccupancyInterval::getOccupiedFrom));

            LocalDate previousEnd = null;
            boolean first = true;

            for (ContractOccupancyInterval current : intervals) {
                if (!first &&
                        (previousEnd == null ||
                                current.getOccupiedFrom()
                                        .isBefore(previousEnd))) {
                    throw conflict(
                            "Overlapping occupancy history");
                }

                first = false;
                previousEnd = current.getOccupiedToExclusive();
            }
        }


// Actor must come from authenticated SecurityContext,
// never from caller-provided JSON.
        Authentication authentication =
                SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null ||
                !authentication.isAuthenticated()) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Authentication required");
        }

        boolean isOwner = authentication.getAuthorities()
                .stream()
                .anyMatch(a -> "ROLE_OWNER".equals(a.getAuthority()));

        if (!isOwner) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "OWNER permission required");
        }

        UUID certifiedBy;

        try {
            certifiedBy = UUID.fromString(authentication.getName());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Invalid authenticated user ID");
        }

        // All audit values are persisted in the same transaction.
        snapshot.setCertifiedBy(certifiedBy);
        snapshot.setCertifiedAt(
                LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC));
        snapshot.setCertificationNote(verifiedNote);
        snapshot.setOccupancyCertified(true);

        return snapshots.save(snapshot);

    }

    static LocalDate certificationEnd(RentalContract contract, BillingPeriodSnapshot snapshot,
                                      CheckoutSettlement checkout, LocalDate today) {
        LocalDate start = snapshot.getPeriodStart();
        LocalDate end = snapshot.getPeriodEndExclusive();

        if (start == null || end == null ||
                !start.isBefore(end)) {
            throw conflict("Invalid billing period dates");
        }

        LocalDate contractEnd = contract.getEndDate();
        if (contract.getStartDate() == null || contractEnd == null ||
                start.isBefore(contract.getStartDate()) || !start.isBefore(contractEnd)) {
            throw conflict("Billing period outside contract term");
        }

        boolean beforeNominalEnd = today.isBefore(end);
        LocalDate effectiveEnd = end.isBefore(contractEnd) ? end : contractEnd;
        if (checkout == null && beforeNominalEnd) {
            throw conflict("Billing period has not ended yet");
        }
        if (checkout != null) {
            LocalDate checkoutDate = checkout.getCheckoutDate();
            if (checkoutDate == null) {
                throw conflict("Checkout day usage is unknown");
            }
            if (beforeNominalEnd && checkoutDate.isAfter(today)) {
                throw conflict("Billing period has not ended yet");
            }
            if (beforeNominalEnd || checkoutDate.isBefore(end)) {
                Boolean usedOnCheckoutDate = checkout.getUsedRoomOnCheckoutDate();
                if (usedOnCheckoutDate == null) {
                    throw conflict("Checkout day usage is unknown");
                }
                LocalDate checkoutEnd = CheckoutBillingCutoff.effectiveEnd(
                        checkoutDate, usedOnCheckoutDate, contractEnd);
                if (checkoutEnd.isBefore(effectiveEnd)) {
                    effectiveEnd = checkoutEnd;
                }
            }
        }
        if (!start.isBefore(effectiveEnd)) {
            throw conflict("Billing period has no billable days");
        }
        if (effectiveEnd.isAfter(today)) {
            throw conflict("Billing period has not ended yet");
        }

        return effectiveEnd;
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
