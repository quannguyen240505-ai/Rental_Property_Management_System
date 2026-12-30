package com.rental.rental.security;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.Objects;

public final class WorkloadJwtClaimsValidator implements OAuth2TokenValidator<Jwt> {
    private final String allowedClientId;

    public WorkloadJwtClaimsValidator(String allowedClientId) {
        if (allowedClientId == null || allowedClientId.isBlank()) {
            throw new IllegalArgumentException("Allowed workload client ID is required");
        }
        this.allowedClientId = allowedClientId;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        String clientId = jwt.getClaimAsString("client_id");
        String sub = jwt.getSubject();
        String jti = jwt.getClaimAsString("jti");
        Instant iat = jwt.getIssuedAt();
        Instant exp = jwt.getExpiresAt();
        Instant now = Instant.now();

        boolean invalid = !Objects.equals("at+jwt", jwt.getHeaders().get("typ"))
                || !allowedClientId.equals(clientId)
                || !allowedClientId.equals(sub)
                || jti == null || jti.isBlank()
                || iat == null || exp == null
                || iat.isAfter(now.plusSeconds(30))
                || !exp.isAfter(iat)
                || exp.isAfter(iat.plusSeconds(300));

        if (invalid) {
            return OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "Invalid workload token claims", null));
        }
        return OAuth2TokenValidatorResult.success();
    }
}
