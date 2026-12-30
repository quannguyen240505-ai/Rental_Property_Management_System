package com.rental.rental.service;

import com.rental.rental.dto.DepositSummaryResponse;
import com.rental.rental.dto.AppliedDepositsResponse;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.ContractDepositRepository;
import com.rental.rental.repository.RentalContractRepository;
import com.rental.rental.access.RentalContractAccessService;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
public class ContractDepositService {

    private final ContractDepositRepository depositRepository;
    private final RentalContractRepository contractRepository;
    private final RentalContractAccessService contractAccessService;

    public ContractDepositService(
            ContractDepositRepository depositRepository,
            RentalContractRepository contractRepository,
            RentalContractAccessService contractAccessService
    ) {
        this.depositRepository = depositRepository;
        this.contractRepository = contractRepository;
        this.contractAccessService = contractAccessService;
    }

    @Transactional(readOnly = true)
    public DepositSummaryResponse getDepositSummary(UUID contractId) {

        RentalContract contract = accessibleContract(contractId);

        Long applied = depositRepository
                .sumAppliedAmountByContractId(contractId);

        if (applied == null) {
            applied = 0L;
        }

        return summary(contractId, contract.getDepositRequired(), applied);
    }

    @Transactional(readOnly = true)
    public AppliedDepositSnapshot getAppliedDepositSnapshot(UUID contractId) {
        RentalContract contract = accessibleContract(contractId);
        var receipts = depositRepository.findByContract_IdOrderByCreatedAtAsc(contractId).stream()
                .map(deposit -> new AppliedDepositsResponse.AppliedReceipt(
                        deposit.getId(), deposit.getSourceReceiptId(),
                        deposit.getSourceReceiptId() == null ? null : deposit.getSourceReceiptId().toString(),
                        AppliedDepositsResponse.SourceType.UNKNOWN, deposit.getAppliedAmount(),
                        AppliedDepositsResponse.Status.APPLIED))
                .toList();
        long applied = receipts.stream().mapToLong(AppliedDepositsResponse.AppliedReceipt::appliedAmount).sum();
        return new AppliedDepositSnapshot(contract.getHoldId(), contract.getRoomId(),
                contract.getTenantProfile().getUserId(),
                summary(contractId, contract.getDepositRequired(), applied), receipts);
    }

    private RentalContract accessibleContract(UUID contractId) {
        RentalContract contract = contractRepository.findById(contractId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Rental contract not found"
                ));
        contractAccessService.requireContractAccess(contract);
        return contract;
    }

    private DepositSummaryResponse summary(UUID contractId, long required, long applied) {
        return new DepositSummaryResponse(contractId, required, applied, Math.max(0L, required - applied));
    }

    public record AppliedDepositSnapshot(UUID holdId, UUID roomId, UUID customerId,
            DepositSummaryResponse summary, List<AppliedDepositsResponse.AppliedReceipt> receipts) {}
}
