package com.rental.rental.service;
import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.property.*;
import com.rental.rental.repository.ContractDepositRepository;
import com.rental.rental.repository.RentalContractRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.nio.ByteBuffer;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import static com.rental.rental.service.RentalFinanceOperationStore.bytes;
@Service
public class RentalPropertyActivationService {
    private final RentalContractRepository contracts;
    private final ContractDepositRepository deposits;
    private final RoomActivationLockManager roomLocks;
    private final RentalContractAccessService access;
    private final BillingContextInitializationService billing;
    private final PropertyVerificationClient verification;
    private final JdbcTemplate jdbc;
    public RentalPropertyActivationService(
            RentalContractRepository contracts,
            ContractDepositRepository deposits,
            RoomActivationLockManager roomLocks,
            RentalContractAccessService access,
            BillingContextInitializationService billing,
            PropertyVerificationClient verification,
            JdbcTemplate jdbc) {
        this.contracts = contracts;
        this.deposits = deposits;
        this.roomLocks = roomLocks;
        this.access = access;
        this.billing = billing;
        this.verification = verification;
        this.jdbc = jdbc;
    }
    public record ActivationIntent(
            UUID roomId,
            PropertyOccupyRequest request,
            long contractVersion,
            String status,
            Instant acknowledgedAt
    ) {
        public ActivationIntent(UUID roomId, PropertyOccupyRequest request, long contractVersion, String status) {
            this(roomId, request, contractVersion, status, null);
        }
    }
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ActivationIntent prepare(UUID contractId) {
        RentalContract contract = lockContract(contractId);
        access.requireContractAccess(contract);
        roomLocks.lockRoom(contract.getRoomId());
        var existing = findIntent(contractId);
        if (existing.isPresent()) {
            var intent = existing.get();
            require(
                    "PENDING".equals(intent.status())
                            && contract.getStatus()
                                    == ContractStatus.DRAFT
                    || "ACKNOWLEDGED".equals(intent.status())
                            && contract.getStatus()
                                    == ContractStatus.ACTIVE,
                    "Activation intent is no longer eligible"
            );
            if ("PENDING".equals(intent.status())) {
                verifyContractIdentity(contract, intent);
                validateTermsAndDeposit(contract);
            }
            return intent;
        }
        require(
                contract.getStatus() == ContractStatus.DRAFT,
                "Only DRAFT contracts can be activated"
        );
        UUID tenantUserId = tenantUserId(contract);
        require(
                tenantUserId != null,
                "Tenant must be linked to an Auth user"
        );
        require(
                contract.getApplicableFeesStatus()
                        == com.rental.rental.entity.ApplicableFeesStatus.CONFIRMED
                        && contract.getApplicableFees() != null
                        && contract.getApplicableFeesVersion() != null
                        && contract.getApplicableFeesVersion() >= 1L
                        && contract.getApplicableFeesFingerprint() != null
                        && !contract.getApplicableFeesFingerprint().isBlank(),
                "APPLICABLE_FEES_NOT_CONFIRMED"
        );
        validateTermsAndDeposit(contract);
        verifyNoOtherActiveContract(contract);
        Long pending = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM rental_property_activation_intents
                WHERE room_id = ?
                  AND contract_id <> ?
                  AND status = 'PENDING'
                """,
                Long.class,
                bytes(contract.getRoomId()),
                bytes(contractId)
        );
        require(
                pending != null && pending == 0L,
                "Room already has a pending activation"
        );
        Long unresolvedRelease = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM rental_property_release_intents
                WHERE room_id = ?
                  AND status <> 'ACKNOWLEDGED'
                """,
                Long.class,
                bytes(contract.getRoomId())
        );
        require(
                unresolvedRelease != null
                        && unresolvedRelease == 0L,
                "Room has an unresolved release intent"
        );
        var authentication =
                SecurityContextHolder.getContext()
                        .getAuthentication();
        require(
                authentication != null
                        && authentication.isAuthenticated(),
                "Authentication required"
        );
        var eligibility = verification.getContractEligibility(
                contract.getRoomId(),
                authentication.getName()
        );
        validateEligibility(
                contract, tenantUserId, eligibility);
        var request = new PropertyOccupyRequest(
                UUID.randomUUID(),
                contractId,
                eligibility.propertyId(),
                UUID.randomUUID(),
                tenantUserId,
                contract.getHoldId()
        );
        jdbc.update("""
                INSERT INTO rental_property_activation_intents
                    (operation_id, contract_id, property_id,
                     room_id, occupancy_id, tenant_user_id,
                     hold_id, contract_version, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PENDING')
                """,
                bytes(request.operationId()),
                bytes(contractId),
                bytes(request.propertyId()),
                bytes(contract.getRoomId()),
                bytes(request.occupancyId()),
                bytes(tenantUserId),
                nullableBytes(request.holdId()),
                contract.getVersion()
        );
        return new ActivationIntent(
                contract.getRoomId(),
                request,
                contract.getVersion(),
                "PENDING"
        );
    }
    /*
     * Internal service method.
     * Only a trusted Property dispatcher may supply the ACK.
     * Never expose this method to an ordinary user endpoint.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RentalContract acknowledge(
            UUID contractId,
            PropertyLifecycleAck ack) {
        RentalContract contract = lockContract(contractId);
        roomLocks.lockRoom(contract.getRoomId());
        ActivationIntent intent = findIntent(contractId)
                .orElseThrow(() ->
                        new ContractConflictException(
                                "Activation intent not found"));
        validateAck(intent, ack);
        if ("ACKNOWLEDGED".equals(intent.status())) {
            require(
                    contract.getStatus() == ContractStatus.ACTIVE,
                    "Activation has already been completed"
            );
            return contract;
        }
        require(
                contract.getStatus() == ContractStatus.DRAFT,
                "Stale activation ACK"
        );
        verifyContractIdentity(contract, intent);
        validateTermsAndDeposit(contract);
        verifyNoOtherActiveContract(contract);
        contract.setStatus(ContractStatus.ACTIVE);
        RentalContract saved = contracts.saveAndFlush(contract);
        billing.initializeFirstPeriod(saved);
        int changed = jdbc.update("""
                UPDATE rental_property_activation_intents
                SET status = 'ACKNOWLEDGED',
                    acknowledged_at = ?
                WHERE operation_id = ?
                  AND status = 'PENDING'
                """,
                Timestamp.from(ack.appliedAt()),
                bytes(intent.request().operationId())
        );
        require(
                changed == 1,
                "Activation intent changed concurrently"
        );
        return saved;
    }
    /*
     * Internal recovery path.
     * May resume only an existing durable activation intent.
     * Must never create a new intent or impersonate a user.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ActivationIntent prepareRecovery(UUID contractId) {
        RentalContract contract = lockContract(contractId);
        roomLocks.lockRoom(contract.getRoomId());
        ActivationIntent intent = findIntent(contractId)
                .orElseThrow(() ->
                        new ContractConflictException(
                                "Activation recovery intent not found"));
        if ("ACKNOWLEDGED".equals(intent.status())) {
            require(
                    contract.getStatus() == ContractStatus.ACTIVE
                            || contract.getStatus() == ContractStatus.ENDED,
                    "Acknowledged activation state is inconsistent");
            return intent;
        }
        require(
                "PENDING".equals(intent.status())
                        && contract.getStatus() == ContractStatus.DRAFT,
                "Activation is not eligible for recovery");
        verifyContractIdentity(contract, intent);
        validateTermsAndDeposit(contract);
        verifyNoOtherActiveContract(contract);
        Long unresolvedRelease = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM rental_property_release_intents
                WHERE room_id = ?
                  AND status <> 'ACKNOWLEDGED'
                """,
                Long.class,
                bytes(contract.getRoomId())
        );
        require(
                unresolvedRelease != null
                        && unresolvedRelease == 0L,
                "Room has an unresolved release intent");
        return intent;
    }
    Optional<ActivationIntent> findIntent(UUID contractId) {
        return jdbc.query("""
                SELECT operation_id, contract_id, property_id,
                       room_id, occupancy_id, tenant_user_id,
                       hold_id, contract_version, status, acknowledged_at
                FROM rental_property_activation_intents
                WHERE contract_id = ?
                """,
                (rs, rowNum) -> {
                    Timestamp acknowledgedAt = rs.getTimestamp("acknowledged_at");
                    return new ActivationIntent(
                            uuid(rs.getBytes("room_id")),
                            new PropertyOccupyRequest(
                                    uuid(rs.getBytes("operation_id")),
                                    uuid(rs.getBytes("contract_id")),
                                    uuid(rs.getBytes("property_id")),
                                    uuid(rs.getBytes("occupancy_id")),
                                    uuid(rs.getBytes("tenant_user_id")),
                                    uuid(rs.getBytes("hold_id"))
                            ),
                            rs.getLong("contract_version"),
                            rs.getString("status"),
                            acknowledgedAt == null ? null : acknowledgedAt.toInstant()
                    );
                },
                bytes(contractId)
        ).stream().findFirst();
    }
    private RentalContract lockContract(UUID contractId) {
        if (contractId == null) {
            throw new IllegalArgumentException(
                    "Contract ID is required");
        }
        return contracts.findByIdForUpdate(contractId)
                .orElseThrow(() ->
                        new ResourceNotFoundException(
                                "Rental contract not found"));
    }
    private void validateTermsAndDeposit(
            RentalContract contract) {
        require(
                contract.getStartDate() != null
                        && contract.getEndDate() != null
                        && contract.getEndDate().isAfter(
                                contract.getStartDate())
                        && contract.getRentAmount() != null
                        && contract.getRentAmount() >= 0L
                        && contract.getDepositRequired() != null
                        && contract.getDepositRequired() >= 0L
                        && contract.getVersion() != null,
                "Invalid contract terms"
        );
        Long applied =
                deposits.sumAppliedAmountByContractId(
                        contract.getId());
        long amount = applied == null ? 0L : applied;
        require(
                amount >= 0L
                        && amount >= contract.getDepositRequired(),
                "Contract deposit is not fully paid"
        );
    }
    private void verifyNoOtherActiveContract(
            RentalContract contract) {
        Long active = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM rental_contracts
                WHERE room_id = ?
                  AND id <> ?
                  AND status = 'ACTIVE'
                """,
                Long.class,
                bytes(contract.getRoomId()),
                bytes(contract.getId())
        );
        require(
                active != null && active == 0L,
                "Room already has an ACTIVE contract"
        );
    }
    private static void validateEligibility(
            RentalContract contract,
            UUID tenantUserId,
            RoomContractEligibilityResponse eligibility) {
        require(
                eligibility != null
                        && contract.getRoomId().equals(
                                eligibility.roomId())
                        && eligibility.propertyId() != null
                        && Boolean.TRUE.equals(
                                eligibility.eligible())
                        && eligibility.roomStatus() != null,
                "Property eligibility is invalid"
        );
        switch (eligibility.roomStatus()) {
            case "AVAILABLE" -> require(
                    contract.getHoldId() == null
                            && eligibility.holdId() == null
                            && Boolean.FALSE.equals(
                                    eligibility.requiresHoldId()),
                    "AVAILABLE room must not use a hold"
            );
            case "RESERVED" -> require(
                    contract.getHoldId() != null
                            && contract.getHoldId().equals(
                                    eligibility.holdId())
                            && Boolean.TRUE.equals(
                                    eligibility.requiresHoldId())
                            && "APPROVED".equals(
                                    eligibility.holdStatus())
                            && tenantUserId.equals(
                                    eligibility.customerId()),
                    "Approved hold and matching tenant required"
            );
            default -> throw new ContractConflictException(
                    "Room is not eligible for occupation");
        }
    }
    private static void verifyContractIdentity(
            RentalContract contract,
            ActivationIntent intent) {
        require(
                contract.getId().equals(
                        intent.request().contractId())
                        && contract.getRoomId().equals(
                                intent.roomId())
                        && Objects.equals(
                                tenantUserId(contract),
                                intent.request().tenantUserId())
                        && Objects.equals(
                                contract.getHoldId(),
                                intent.request().holdId())
                        && Objects.equals(
                                contract.getVersion(),
                                intent.contractVersion()),
                "Contract changed after activation intent creation"
        );
    }
    private static void validateAck(
            ActivationIntent intent,
            PropertyLifecycleAck ack) {
        var request = intent.request();
        require(
                ack != null
                        && request.operationId().equals(
                                ack.operationId())
                        && request.contractId().equals(
                                ack.contractId())
                        && request.propertyId().equals(
                                ack.propertyId())
                        && request.occupancyId().equals(
                                ack.occupancyId())
                        && intent.roomId().equals(
                                ack.roomId())
                        && "OCCUPIED".equals(
                                ack.roomStatus())
                        && ack.appliedAt() != null,
                "Invalid Property OCCUPIED ACK"
        );
    }
    private static UUID tenantUserId(
            RentalContract contract) {
        return contract.getTenantProfile() == null
                ? null
                : contract.getTenantProfile().getUserId();
    }
    private static byte[] nullableBytes(UUID id) {
        return id == null ? null : bytes(id);
    }
    private static UUID uuid(byte[] data) {
        if (data == null) {
            return null;
        }
        ByteBuffer buffer = ByteBuffer.wrap(data);
        return new UUID(
                buffer.getLong(),
                buffer.getLong()
        );
    }
    private static void require(
            boolean condition,
            String message) {
        if (!condition) {
            throw new ContractConflictException(message);
        }
    }
}
