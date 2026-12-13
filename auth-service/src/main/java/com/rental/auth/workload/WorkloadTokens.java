package com.rental.auth.workload;

import java.net.URI;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

final class WorkloadTokens {
    private final WorkloadClientRegistry clients;
    private final WorkloadProperties properties;
    private final Clock clock;
    private final JwtEncoder encoder;
    private final JwsHeader header;
    private final JWKSet publicKeys;

    WorkloadTokens(WorkloadProperties properties, WorkloadSigningKeys keys, Clock clock) {
        validateIssuer(properties.issuer());
        if (properties.ttlSeconds() < 1 || properties.ttlSeconds() > 3600) {
            throw new IllegalStateException("WORKLOAD_AUTH_TOKEN_TTL_SECONDS must be between 1 and 3600");
        }
        this.clients = new WorkloadClientRegistry(properties.clients());
        this.properties = properties;
        this.clock = clock;
        this.encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(keys.activeKey())));
        this.header = JwsHeader.with(SignatureAlgorithm.RS256).type("at+jwt").keyId(keys.activeKey().getKeyID()).build();
        this.publicKeys = keys.publicKeys();
    }

    Map<String, Object> issue(String clientId, String secret, String audience, String scope) {
        var grant = clients.authorize(clientId, secret, audience, scope);
        var issuedAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        var claims = JwtClaimsSet.builder()
                .issuer(properties.issuer())
                .audience(List.of(grant.audience()))
                .subject(grant.clientId())
                .claim("client_id", grant.clientId())
                .issuedAt(issuedAt)
                .expiresAt(issuedAt.plusSeconds(properties.ttlSeconds()))
                .id(UUID.randomUUID().toString())
                .claim("scope", grant.scope())
                .build();
        String accessToken = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return Map.of("access_token", accessToken, "token_type", "Bearer",
                "expires_in", properties.ttlSeconds(), "scope", grant.scope());
    }

    Map<String, Object> jwks() {
        return publicKeys.toJSONObject(true);
    }

    private static void validateIssuer(String value) {
        if (value != null) {
            try {
                URI issuer = URI.create(value);
                String host = issuer.getHost();
                boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
                boolean secure = "https".equalsIgnoreCase(issuer.getScheme())
                        || (loopback && "http".equalsIgnoreCase(issuer.getScheme()));
                if (secure && host != null && issuer.getUserInfo() == null
                        && issuer.getQuery() == null && issuer.getFragment() == null) {
                    return;
                }
            } catch (IllegalArgumentException ex) {
                // Keep the configuration value out of startup errors.
            }
        }
        throw new IllegalStateException("WORKLOAD_AUTH_ISSUER must be an HTTPS URL (HTTP is allowed on loopback)");
    }
}
