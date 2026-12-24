package com.rental.auth.service;

import java.time.Instant;
import java.util.UUID;

public interface TenantRoleVerifier {
    Evidence verify(UUID target, UUID contract);

    record Evidence(UUID targetUserId, UUID contractId, UUID tenantProfileId,
                    long contractVersion, UUID activationOperationId, UUID occupancyId,
                    Instant verifiedAt) {}
}
