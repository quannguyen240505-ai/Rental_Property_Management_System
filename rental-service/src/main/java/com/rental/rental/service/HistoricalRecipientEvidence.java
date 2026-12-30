package com.rental.rental.service;

import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.property.PropertyOccupancyHistoryClient.History;
import com.rental.rental.property.PropertyOccupancyHistoryClient.Occupancy;
import com.rental.rental.repository.CheckoutSettlementRepository;
import com.rental.rental.repository.RentalContractRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;

@Service
public class HistoricalRecipientEvidence {
    private final RentalContractRepository contracts;
    private final RentalPropertyActivationService activations;
    private final CheckoutSettlementRepository checkouts;

    public HistoricalRecipientEvidence(RentalContractRepository contracts,
            RentalPropertyActivationService activations, CheckoutSettlementRepository checkouts) {
        this.contracts = contracts;
        this.activations = activations;
        this.checkouts = checkouts;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<UUID> resolve(History history) {
        var recipients = new TreeSet<UUID>();
        var occupiedRooms = new HashSet<UUID>();
        var candidates = history.candidateOccupancies().stream()
                .sorted(Comparator.comparing(Occupancy::contractId)).toList();
        for (var candidate : candidates) {
            // Checkout and activation take an exclusive lock on the same contract before writing evidence.
            var contract = contracts.findByIdForHistoricalRecipient(candidate.contractId())
                    .orElseThrow(HistoricalRecipientEvidence::unverified);
            verifyActivation(contract, candidate);
            var handedOverAt = verifiedHandover(contract, candidate);
            Instant event = history.occurredAt();
            if (!event.isBefore(candidate.occupiedAt()) && (handedOverAt == null || event.isBefore(handedOverAt))) {
                if (!occupiedRooms.add(candidate.roomId())) {
                    throw unverified();
                }
                recipients.add(candidate.tenantUserId());
            }
        }
        return List.copyOf(recipients);
    }

    private void verifyActivation(RentalContract contract, Occupancy candidate) {
        var intent = activations.findIntent(candidate.contractId())
                .orElseThrow(HistoricalRecipientEvidence::unverified);
        var request = intent.request();
        if (!candidate.roomId().equals(contract.getRoomId())
                || contract.getTenantProfile() == null
                || !candidate.tenantUserId().equals(contract.getTenantProfile().getUserId())
                || !candidate.roomId().equals(intent.roomId())
                || !candidate.propertyId().equals(request.propertyId())
                || !candidate.occupancyId().equals(request.occupancyId())
                || !candidate.tenantUserId().equals(request.tenantUserId())
                || !Objects.equals(contract.getHoldId(), request.holdId())) {
            throw unverified();
        }
        switch (contract.getStatus()) {
            case ACTIVE, ENDED -> {
                if (!"ACKNOWLEDGED".equals(intent.status()) || !candidate.occupiedAt().equals(intent.acknowledgedAt())) {
                    throw unverified();
                }
            }
            case DRAFT -> {
                // Property may have committed OCCUPY before Rental received the ACK.
                if (!"PENDING".equals(intent.status()) || intent.acknowledgedAt() != null
                        || !Objects.equals(contract.getVersion(), intent.contractVersion())) {
                    throw unverified();
                }
            }
            default -> throw unverified();
        }
    }

    private Instant verifiedHandover(RentalContract contract, Occupancy candidate) {
        var checkout = checkouts.findByContract_Id(candidate.contractId());
        if (checkout.isEmpty()) {
            if (contract.getStatus() == ContractStatus.ENDED || candidate.releasedAt() != null) {
                throw unverified();
            }
            return null;
        }
        Instant handover = checkout.get().getHandedOverAt();
        if (handover == null || contract.getStatus() == ContractStatus.DRAFT
                || handover.isBefore(candidate.occupiedAt())
                || (candidate.releasedAt() != null && (contract.getStatus() != ContractStatus.ENDED
                    || candidate.releasedAt().isBefore(handover)))) {
            throw unverified();
        }
        return handover;
    }

    private static ResponseStatusException unverified() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Rental occupancy evidence cannot be verified");
    }
}
