package com.rental.auth.entity;

import com.rental.auth.service.TenantRoleVerifier.Evidence;
import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

/** Durable successful promotion receipt; no credentials or raw remote response. */
@Entity
@Table(name = "tenant_role_grants")
public class TenantRoleGrant {
    @Id
    @Column(name = "operation_id", nullable = false, updatable = false)
    private UUID operationId;
    @Column(nullable = false, updatable = false)
    private UUID actorId;
    @Column(nullable = false, updatable = false)
    private UUID targetId;
    @Column(nullable = false, updatable = false)
    private UUID contractId;
    @Column(nullable = false, updatable = false, length = 500)
    private String reason;
    @Column(nullable = false, updatable = false)
    private UUID tenantProfileId;
    @Column(nullable = false, updatable = false)
    private long contractVersion;
    @Column(nullable = false, updatable = false)
    private UUID activationOperationId;
    @Column(nullable = false, updatable = false)
    private UUID occupancyId;
    @Column(nullable = false, updatable = false)
    private Instant verifiedAt;
    @Column(nullable = false, updatable = false)
    private long resultingTokenVersion;

    protected TenantRoleGrant() {}

    public TenantRoleGrant(UUID operationId, UUID actorId, UUID targetId, UUID contractId,
                           String reason, Evidence evidence, long resultingTokenVersion) {
        this.operationId = operationId;
        this.actorId = actorId;
        this.targetId = targetId;
        this.contractId = contractId;
        this.reason = reason;
        this.tenantProfileId = evidence.tenantProfileId();
        this.contractVersion = evidence.contractVersion();
        this.activationOperationId = evidence.activationOperationId();
        this.occupancyId = evidence.occupancyId();
        this.verifiedAt = evidence.verifiedAt();
        this.resultingTokenVersion = resultingTokenVersion;
    }

    public boolean matches(UUID actor, UUID target, UUID contract, String reason) {
        return actorId.equals(actor) && targetId.equals(target)
                && contractId.equals(contract) && this.reason.equals(reason);
    }

    public long getResultingTokenVersion() { return resultingTokenVersion; }
}
