package com.rental.auth.service;

import com.rental.auth.dto.request.RoleChangeRequest;
import com.rental.auth.dto.response.UserResponse;
import com.rental.auth.entity.AppUser;
import com.rental.auth.entity.RoleChangeLog;
import com.rental.auth.entity.TenantRoleGrant;
import com.rental.auth.enums.Role;
import com.rental.auth.enums.UserStatus;
import com.rental.auth.exception.ApiException;
import com.rental.auth.repository.RoleChangeLogRepository;
import com.rental.auth.repository.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class TenantRolePromotionService {
    private final boolean enabled;
    private final UserRepository users;
    private final RoleChangeLogRepository logs;
    private final EntityManager entityManager;
    private final ObjectProvider<TenantRoleVerifier> verifiers;
    private final TransactionTemplate read;
    private final TransactionTemplate write;

    public TenantRolePromotionService(UserRepository users, RoleChangeLogRepository logs,
            EntityManager entityManager, ObjectProvider<TenantRoleVerifier> verifiers,
            PlatformTransactionManager transactions,
            @Value("${app.role-management.verifier.enabled:false}") boolean enabled) {
        this.enabled = enabled;
        this.users = users;
        this.logs = logs;
        this.entityManager = entityManager;
        this.verifiers = verifiers;
        this.read = new TransactionTemplate(transactions);
        read.setReadOnly(true);
        this.write = new TransactionTemplate(transactions);
    }

    public boolean enabled() { return enabled; }

    /** No remote call while a local account transaction is open. */
    @Transactional(propagation = Propagation.NEVER)
    public UserResponse promote(UUID actor, long actorTokenVersion, UUID target, RoleChangeRequest request, String key) {
        if (!enabled) throw conflict("RENTAL_INTEGRATION_REQUIRED");
        if (request.role() != Role.TENANT || request.reason() == null
                || request.reason().isBlank() || request.reason().length() > 500) {
            throw invalid("INVALID_ROLE_TRANSITION");
        }
        UUID operation = parseId(key, "IDEMPOTENCY_KEY_REQUIRED");
        UUID contract = parseId(request.contractReference(), "INVALID_CONTRACT_REFERENCE");
        String reason = request.reason().trim();
        Snapshot snapshot = read.execute(status -> {
            entityManager.clear();
            AppUser owner = requireOwner(actor, actorTokenVersion);
            AppUser user = find(target);
            UserResponse replay = replay(operation, actor, target, contract, reason, user);
            if (replay != null) return new Snapshot(0, 0, replay);
            requireCustomer(user);
            return new Snapshot(owner.getRowVersion(), user.getRowVersion(), null);
        });
        if (snapshot.replay() != null) return snapshot.replay();
        TenantRoleVerifier verifier = verifiers.getIfAvailable();
        if (verifier == null) throw unavailable();
        var evidence = verifier.verify(target, contract);
        return write.execute(status -> {
            // Avoid reusing an account cached by OpenEntityManagerInView or the read phase.
            entityManager.clear();
            // A short locking read guards the initiating OWNER against token revocation
            // between final authorization and commit. No remote call occurs here.
            AppUser owner = entityManager.find(AppUser.class, actor, LockModeType.PESSIMISTIC_READ);
            checkOwner(owner, actorTokenVersion);
            if (owner.getRowVersion() != snapshot.ownerRevision()) throw conflict("ACCOUNT_CONCURRENT_UPDATE");
            AppUser user = find(target);
            UserResponse replay = replay(operation, actor, target, contract, reason, user);
            if (replay != null) return replay;
            requireCustomer(user);
            if (user.getRowVersion() != snapshot.targetRevision()) throw conflict("ACCOUNT_CONCURRENT_UPDATE");
            if (evidence == null || !target.equals(evidence.targetUserId())
                    || !contract.equals(evidence.contractId()) || evidence.tenantProfileId() == null
                    || evidence.activationOperationId() == null || evidence.occupancyId() == null
                    || evidence.contractVersion() < 0
                    || !RentalTenantRoleVerifier.fresh(evidence.verifiedAt(), Instant.now())) {
                throw unavailable();
            }
            user.setRole(Role.TENANT);
            user.invalidateTokens();
            logs.save(new RoleChangeLog(target, actor, Role.CUSTOMER, Role.TENANT, reason, contract.toString()));
            // Persist rather than merge: a duplicate operation key cannot overwrite a receipt.
            entityManager.persist(new TenantRoleGrant(operation, actor, target, contract, reason,
                    evidence, user.getTokenVersion()));
            users.flush();
            return UserResponse.from(user);
        });
    }

    private UserResponse replay(UUID operation, UUID actor, UUID target, UUID contract,
                                String reason, AppUser user) {
        TenantRoleGrant existing = entityManager.find(TenantRoleGrant.class, operation);
        if (existing == null) return null;
        if (!existing.matches(actor, target, contract, reason)
                || user.getRole() != Role.TENANT || user.getStatus() != UserStatus.ACTIVE
                || user.getTokenVersion() != existing.getResultingTokenVersion()) {
            throw conflict("IDEMPOTENCY_CONFLICT");
        }
        return UserResponse.from(user);
    }

    private AppUser requireOwner(UUID actor, long actorTokenVersion) {
        AppUser owner = users.findById(actor).orElseThrow(TenantRolePromotionService::forbidden);
        checkOwner(owner, actorTokenVersion);
        return owner;
    }

    private static void checkOwner(AppUser owner, long actorTokenVersion) {
        if (owner == null || owner.getRole() != Role.OWNER || owner.getStatus() != UserStatus.ACTIVE
                || owner.getTokenVersion() != actorTokenVersion) throw forbidden();
    }

    private AppUser find(UUID target) {
        return users.findById(target).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "User not found"));
    }

    private static void requireCustomer(AppUser user) {
        if (user.getRole() != Role.CUSTOMER || user.getStatus() != UserStatus.ACTIVE) {
            throw conflict("ACCOUNT_NOT_ELIGIBLE");
        }
    }

    private static UUID parseId(String raw, String code) {
        try {
            UUID id = UUID.fromString(raw);
            if (!id.toString().equalsIgnoreCase(raw) || id.equals(new UUID(0, 0))) throw invalid(code);
            return id;
        } catch (RuntimeException ex) {
            throw invalid(code);
        }
    }

    private static ApiException invalid(String code) {
        return new ApiException(HttpStatus.BAD_REQUEST, code, "Valid UUID and role change request required");
    }

    private static ApiException conflict(String code) {
        return new ApiException(HttpStatus.CONFLICT, code, "Tenant role promotion not permitted");
    }

    private static ApiException forbidden() {
        return new ApiException(HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Insufficient permissions");
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "RENTAL_VERIFIER_UNAVAILABLE",
                "Rental verification unavailable or invalid");
    }

    private record Snapshot(long ownerRevision, long targetRevision, UserResponse replay) {}
}
