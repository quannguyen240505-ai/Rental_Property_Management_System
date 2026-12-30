package com.rental.auth.workload;

import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Issues a dedicated workload JWT through the existing registry/signing path.
 * No user JWT, service-key fallback or self-HTTP call. */
@Component
public class TenantVerifierWorkloadCredential {
    public static final String CLIENT = "auth-rental-role-verifier";
    public static final String AUDIENCE = "rental-service";
    public static final String SCOPE = "rental.tenant-role.verify";
    private final Optional<WorkloadTokens> tokens;
    private final String secret;

    TenantVerifierWorkloadCredential(Optional<WorkloadTokens> tokens,
            @Value("${app.role-management.verifier.client-secret:}") String secret) {
        this.tokens = tokens;
        this.secret = secret;
    }

    public String issue() {
        if (secret.isBlank()) throw new IllegalStateException("Verifier credential unavailable");
        var issuer = tokens.orElseThrow(() -> new IllegalStateException("Workload issuer unavailable"));
        Object token = issuer.issue(CLIENT, secret, AUDIENCE, SCOPE).get("access_token");
        if (!(token instanceof String value) || value.isBlank()) {
            throw new IllegalStateException("Verifier credential unavailable");
        }
        return value;
    }
}
