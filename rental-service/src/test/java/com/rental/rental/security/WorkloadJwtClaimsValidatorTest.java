package com.rental.rental.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class WorkloadJwtClaimsValidatorTest {
    private final WorkloadJwtClaimsValidator validator =
            new WorkloadJwtClaimsValidator("property-rental-lookup");

    private Jwt token(String typ, String sub, String clientId, Instant issuedAt, Instant expiresAt) {
        return Jwt.withTokenValue("unit-test-only")
                .header("alg", "RS256")
                .header("typ", typ)
                .subject(sub)
                .claim("client_id", clientId)
                .claim("jti", UUID.randomUUID().toString())
                .issuedAt(issuedAt)
                .expiresAt(expiresAt)
                .build();
    }

    @Test
    void acceptsExpectedWorkload() {
        Instant iat = Instant.now().minusSeconds(10);
        assertFalse(validator.validate(token("at+jwt", "property-rental-lookup",
                "property-rental-lookup", iat, iat.plusSeconds(300))).hasErrors());
    }

    @Test
    void rejectsUserJwtType() {
        Instant iat = Instant.now();
        assertTrue(validator.validate(token("JWT", "property-rental-lookup",
                "property-rental-lookup", iat, iat.plusSeconds(300))).hasErrors());
    }

    @Test
    void rejectsUnapprovedClientIdentity() {
        Instant iat = Instant.now();
        assertTrue(validator.validate(token("at+jwt", "other-client",
                "other-client", iat, iat.plusSeconds(300))).hasErrors());
    }

    @Test
    void rejectsSubNotMatchingClientId() {
        Instant iat = Instant.now();
        assertTrue(validator.validate(token("at+jwt", "other-client",
                "property-rental-lookup", iat, iat.plusSeconds(300))).hasErrors());
    }

    @Test
    void rejectsExcessiveTokenLifetime() {
        Instant iat = Instant.now();
        assertTrue(validator.validate(token("at+jwt", "property-rental-lookup",
                "property-rental-lookup", iat, iat.plusSeconds(1000))).hasErrors());
    }

    @Test
    void rejectsFutureIatOutsideSkew() {
        Instant iat = Instant.now().plusSeconds(60);
        assertTrue(validator.validate(token("at+jwt", "property-rental-lookup",
                "property-rental-lookup", iat, iat.plusSeconds(300))).hasErrors());
    }
}
