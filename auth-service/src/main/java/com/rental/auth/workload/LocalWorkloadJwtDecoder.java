package com.rental.auth.workload;

import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.BadJOSEException;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

final class LocalWorkloadJwtDecoder {
    private static final List<String> AUDIENCE = List.of("auth-service");
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(30);
    private static final Duration MAX_TOKEN_TTL = Duration.ofHours(1);
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final Pattern SCOPE = Pattern.compile("[a-z][a-z0-9._:-]{0,127}");

    private LocalWorkloadJwtDecoder() {
    }

    static JwtDecoder create(String issuer, WorkloadSigningKeys keys) {
        var decoder = NimbusJwtDecoder.withJwkSource(new ImmutableJWKSet<>(keys.publicKeys()))
                .jwsAlgorithm(SignatureAlgorithm.RS256)
                .jwtProcessorCustomizer(processor -> {
                    processor.setJWSTypeVerifier((type, context) -> {
                        if (type == null || !"at+jwt".equals(type.toString())) {
                            throw new BadJOSEException("Invalid workload token type");
                        }
                    });
                    var keySelector = processor.getJWSKeySelector();
                    processor.setJWSKeySelector((header, context) -> header.getKeyID() == null
                            || !IDENTIFIER.matcher(header.getKeyID()).matches()
                            ? List.of() : keySelector.selectJWSKeys(header, context));
                }).build();

        Clock clock = Clock.systemUTC();
        var times = new JwtTimestampValidator(CLOCK_SKEW);
        times.setClock(clock);
        times.setAllowEmptyExpiryClaim(false);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(times, new JwtIssuerValidator(issuer),
                jwt -> validateClaims(jwt, clock)));
        return token -> {
            try {
                return decoder.decode(token);
            } catch (JwtException ex) {
                throw new BadJwtException("Invalid workload token");
            }
        };
    }

    private static OAuth2TokenValidatorResult validateClaims(Jwt jwt, Clock clock) {
        var issuedAt = jwt.getIssuedAt();
        var expiresAt = jwt.getExpiresAt();
        var notBefore = jwt.getNotBefore();
        if (!AUDIENCE.equals(jwt.getAudience())
                || !(jwt.getClaims().get("client_id") instanceof String clientId)
                || !IDENTIFIER.matcher(clientId).matches() || !clientId.equals(jwt.getSubject())
                || jwt.getId() == null || jwt.getId().isBlank()
                || issuedAt == null || issuedAt.isAfter(clock.instant().plus(CLOCK_SKEW))
                || expiresAt == null || !expiresAt.isAfter(issuedAt)
                || Duration.between(issuedAt, expiresAt).compareTo(MAX_TOKEN_TTL) > 0
                || (notBefore != null && !expiresAt.isAfter(notBefore))
                || jwt.hasClaim("roles") || jwt.hasClaim("role")
                || !(jwt.getClaims().get("scope") instanceof String scope)
                || Arrays.stream(scope.split(" ", -1)).anyMatch(value -> !SCOPE.matcher(value).matches())) {
            return OAuth2TokenValidatorResult.failure(new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN));
        }
        return OAuth2TokenValidatorResult.success();
    }
}
