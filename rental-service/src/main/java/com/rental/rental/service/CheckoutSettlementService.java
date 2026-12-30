package com.rental.rental.service;

import com.rental.rental.dto.CheckoutRequest;
import com.rental.rental.dto.CheckoutSettlementResponse;
import com.rental.rental.entity.CheckoutSettlement;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.CheckoutSettlementRepository;
import com.rental.rental.repository.ContractDepositRepository;
import com.rental.rental.repository.RentalContractRepository;
import com.rental.rental.access.RentalContractAccessService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

@Service
public class CheckoutSettlementService {
    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");

    private final RentalContractRepository contractRepository;
    private final ContractDepositRepository depositRepository;
    private final CheckoutSettlementRepository settlementRepository;
    private final RentalContractAccessService contractAccessService;

    private final Clock clock;

    @Autowired
    public CheckoutSettlementService(
            RentalContractRepository contractRepository,
            ContractDepositRepository depositRepository,
            CheckoutSettlementRepository settlementRepository,
            RentalContractAccessService contractAccessService) {
        this(contractRepository, depositRepository, settlementRepository, contractAccessService, Clock.systemUTC());
    }

    CheckoutSettlementService(
            RentalContractRepository contractRepository,
            ContractDepositRepository depositRepository,
            CheckoutSettlementRepository settlementRepository,
            RentalContractAccessService contractAccessService,
            Clock clock) {

        this.contractRepository = contractRepository;
        this.depositRepository = depositRepository;
        this.settlementRepository = settlementRepository;
        this.contractAccessService = contractAccessService;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CheckoutSettlementResponse checkout(UUID contractId, CheckoutRequest request) {
        if (request == null || request.checkoutDate() == null) {
            throw new IllegalArgumentException("Checkout date is required");
        }
        if (request.usedRoomOnCheckoutDate() == null) {
            throw new IllegalArgumentException("Checkout day usage confirmation is required");
        }
        if (request.notes() != null && request.notes().length() > 1000) {
            throw new IllegalArgumentException("Notes cannot exceed 1000 characters");
        }

        // Row lock serializes concurrent checkout requests for the same contract.
        RentalContract contract = contractRepository.findByIdForUpdate(contractId)
                .orElseThrow(() -> new ResourceNotFoundException("Rental contract not found"));
        // Verify contract access before processing checkout.
        contractAccessService.requireContractAccess(contract);
        if (contract.getStatus() != ContractStatus.ACTIVE) {
            throw new ContractConflictException("Only ACTIVE contracts can be checked out");
        }
        if (request.checkoutDate().isBefore(contract.getStartDate())) {
            throw new IllegalArgumentException("Checkout date cannot precede contract start date");
        }

        Instant confirmedAt = clock.instant();
        LocalDate todayInVietnam = LocalDate.ofInstant(confirmedAt, VIETNAM);
        if (request.checkoutDate().isAfter(todayInVietnam)) {
            throw new IllegalArgumentException("Checkout date cannot be in the future");
        }
        if (request.checkoutDate().equals(contract.getStartDate()) && !request.usedRoomOnCheckoutDate()) {
            throw new IllegalArgumentException("Use contract cancellation when checking out on the start date without room usage");
        }

        // Rental records actual handover only. Finance owns all settlement amounts.
        if (settlementRepository.findByContract_Id(contractId).isPresent()) {
            throw new ContractConflictException("Checkout handover already confirmed");
        }
        CheckoutSettlement settlement = new CheckoutSettlement();
        settlement.setContract(contract);
        settlement.setCheckoutDate(request.checkoutDate());
        settlement.setUsedRoomOnCheckoutDate(request.usedRoomOnCheckoutDate());
        settlement.setNotes(request.notes());
        settlement.confirmHandover(confirmedAt);
        // Financial columns deliberately remain NULL until owned by Finance.
        CheckoutSettlement saved = settlementRepository.saveAndFlush(settlement);
        return toResponse(saved);
    }

    @Transactional(readOnly = true)
    public CheckoutSettlementResponse getByContractId(UUID contractId) {

        RentalContract contract = contractRepository.findById(contractId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Rental contract not found"
                ));

        // Verify permission before accessing settlement data.
        contractAccessService.requireContractAccess(contract);

        CheckoutSettlement settlement = settlementRepository
                .findByContract_Id(contractId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Checkout settlement not found"
                ));

        return toResponse(settlement);
    }

    private CheckoutSettlementResponse toResponse(CheckoutSettlement settlement) {
        return new CheckoutSettlementResponse(
                settlement.getId(),
                settlement.getContract().getId(),
                settlement.getContract().getStatus().name(),
                settlement.getCheckoutDate(),
                settlement.getAppliedDeposit(),
                settlement.getDeductionAmount(),
                settlement.getRefundDue(),
                settlement.getNotes(),
                settlement.getUsedRoomOnCheckoutDate()
        );
    }
}
