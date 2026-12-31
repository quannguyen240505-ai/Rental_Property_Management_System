package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.CancelDraftContractRequest;
import com.rental.rental.dto.RentalContractResponse;
import com.rental.rental.dto.UpdateDraftContractRequest;
import com.rental.rental.entity.ApplicableFeesStatus;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.RentalContractRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.Objects;
import java.util.UUID;

import static com.rental.rental.service.RentalFinanceOperationStore.bytes;

@Service
public class DraftContractManagementService {

    private final RentalContractRepository contractRepository;
    private final RentalContractAccessService contractAccessService;
    private final RoomActivationLockManager roomLocks;
    private final JdbcTemplate jdbc;
    private final PaymentReceiptClient paymentReceipts;
    private final boolean draftManagementEnabled;

    public DraftContractManagementService(
            RentalContractRepository contractRepository,
            RentalContractAccessService contractAccessService,
            RoomActivationLockManager roomLocks,
            JdbcTemplate jdbc,
            PaymentReceiptClient paymentReceipts,
            @Value("${rental.draft-management.enabled:false}") boolean draftManagementEnabled) {
        this.contractRepository = contractRepository;
        this.contractAccessService = contractAccessService;
        this.roomLocks = roomLocks;
        this.jdbc = jdbc;
        this.paymentReceipts = paymentReceipts;
        this.draftManagementEnabled = draftManagementEnabled;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RentalContractResponse editDraft(UUID contractId, UpdateDraftContractRequest request) {
        requireOwner();
        requireDraftManagementEnabled();
        if (!request.endDate().isAfter(request.startDate())) {
            throw new IllegalArgumentException("End date must be after start date");
        }

        RentalContract contract = lockAndAuthorize(contractId);
        if (contract.getStatus() == ContractStatus.CANCELLED) {
            throw conflict("CONTRACT_ALREADY_CANCELLED");
        }
        if (contract.getStatus() != ContractStatus.DRAFT) {
            throw conflict("DRAFT_ONLY_EDIT_ALLOWED");
        }
        requireExpectedVersion(contract, request.expectedVersion());
        assertSafeForDraftMutation(contract);

        boolean unchanged = Objects.equals(contract.getStartDate(), request.startDate())
                && Objects.equals(contract.getEndDate(), request.endDate())
                && Objects.equals(contract.getRentAmount(), request.rentAmount())
                && Objects.equals(contract.getDepositRequired(), request.depositRequired());
        if (unchanged) {
            return RentalContractResponse.from(contract);
        }

        if (hasApplicableFeesSnapshot(contract)) {
            throw conflict("DRAFT_HAS_CONFIRMED_APPLICABLE_FEES");
        }

        contract.setStartDate(request.startDate());
        contract.setEndDate(request.endDate());
        contract.setRentAmount(request.rentAmount());
        contract.setDepositRequired(request.depositRequired());

        RentalContract saved = contractRepository.saveAndFlush(contract);
        return RentalContractResponse.from(saved);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RentalContractResponse cancelDraft(UUID contractId, CancelDraftContractRequest request) {
        requireOwner();
        requireDraftManagementEnabled();

        RentalContract contract = lockAndAuthorize(contractId);
        if (contract.getStatus() == ContractStatus.CANCELLED) {
            throw conflict("CONTRACT_ALREADY_CANCELLED");
        }
        if (contract.getStatus() != ContractStatus.DRAFT) {
            throw conflict("DRAFT_ONLY_CANCEL_ALLOWED");
        }
        requireExpectedVersion(contract, request.expectedVersion());
        assertSafeForDraftMutation(contract);

        // Preserve the contract row, creationRequestId, and any audit columns.
        contract.setStatus(ContractStatus.CANCELLED);
        RentalContract saved = contractRepository.saveAndFlush(contract);
        return RentalContractResponse.from(saved);
    }

    private RentalContract lockAndAuthorize(UUID contractId) {
        // Same lock order as activation, deposit apply, and release:
        // lock rental_contracts row first, then room_activation_locks row.
        RentalContract contract = contractRepository.findByIdForUpdate(contractId)
                .orElseThrow(() -> new ResourceNotFoundException("Rental contract not found"));
        contractAccessService.requireContractAccess(contract);
        roomLocks.lockRoom(contract.getRoomId());
        return contract;
    }

    private void assertSafeForDraftMutation(RentalContract contract) {
        if (contract.getHoldId() != null) {
            throw conflict("DRAFT_HAS_LINKED_HOLD");
        }

        byte[] contractIdBytes = bytes(contract.getId());

        if (hasAnyRow("SELECT COUNT(*) FROM contract_deposits WHERE contract_id = ?", contractIdBytes)
                || hasAnyRow("SELECT COUNT(*) FROM rental_deposit_holds WHERE contract_id = ?", contractIdBytes)
                || hasAnyRow("SELECT COUNT(*) FROM rental_deposit_balances WHERE contract_id = ?", contractIdBytes)) {
            throw conflict("DRAFT_HAS_APPLIED_DEPOSIT");
        }

        if (hasAnyRow("SELECT COUNT(*) FROM rental_finance_operations WHERE contract_id = ?", contractIdBytes)
                || hasAnyRow("SELECT COUNT(*) FROM rental_finance_completions WHERE contract_id = ?", contractIdBytes)) {
            throw conflict("DRAFT_HAS_FINANCIAL_RECORDS");
        }

        if (hasAnyRow("SELECT COUNT(*) FROM rental_property_activation_intents WHERE contract_id = ?", contractIdBytes)) {
            throw conflict("DRAFT_HAS_PENDING_ACTIVATION");
        }

        if (hasAnyRow("SELECT COUNT(*) FROM billing_period_snapshots WHERE contract_id = ?", contractIdBytes)
                || hasAnyRow("SELECT COUNT(*) FROM contract_occupancy_intervals WHERE contract_id = ?", contractIdBytes)
                || hasAnyRow("SELECT COUNT(*) FROM checkout_settlements WHERE contract_id = ?", contractIdBytes)
                || hasAnyRow("SELECT COUNT(*) FROM rental_property_release_intents WHERE contract_id = ?", contractIdBytes)) {
            throw conflict("DRAFT_HAS_HISTORICAL_RECORDS");
        }

        // Fail closed if Payment already recorded any top-up receipt (even before applied to Rental ledger),
        // or if Payment verification is unavailable.
        var paymentTopups = paymentReceipts.listTopupReceipts(contract.getId());
        if (paymentTopups != null && !paymentTopups.isEmpty()) {
            throw conflict("DRAFT_HAS_PAYMENT_TOPUP_RECEIPT");
        }
    }

    private boolean hasAnyRow(String sql, byte[] contractIdBytes) {
        Long count = jdbc.queryForObject(sql, Long.class, contractIdBytes);
        return count != null && count > 0L;
    }

    private static boolean hasApplicableFeesSnapshot(RentalContract contract) {
        return contract.getApplicableFeesStatus() != ApplicableFeesStatus.UNSPECIFIED
                || (contract.getApplicableFeesVersion() != null && contract.getApplicableFeesVersion() > 0L)
                || contract.getApplicableFees() != null
                || contract.getApplicableFeesFingerprint() != null;
    }

    private static void requireExpectedVersion(RentalContract contract, Long expectedVersion) {
        if (!Objects.equals(contract.getVersion(), expectedVersion)) {
            throw conflict("CONTRACT_VERSION_CONFLICT");
        }
    }

    private static void requireOwner() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required");
        }
        boolean isOwner = authentication.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_OWNER".equals(authority.getAuthority()));
        if (!isOwner) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only OWNER can modify rental contracts");
        }
    }

    private void requireDraftManagementEnabled() {
        if (!draftManagementEnabled) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "DRAFT_MANAGEMENT_DISABLED");
        }
    }

    private static ResponseStatusException conflict(String code) {
        return new ResponseStatusException(HttpStatus.CONFLICT, code);
    }
}
