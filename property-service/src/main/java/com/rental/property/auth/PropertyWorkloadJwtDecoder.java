package com.rental.property.auth;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.BadJOSEException;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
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

final class PropertyWorkloadJwtDecoder {
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(30);
    private static final Duration MAX_TOKEN_TTL = Duration.ofHours(1);
    private static final Duration JWKS_CACHE_TTL = Duration.ofMinutes(5);
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final Pattern SCOPE = Pattern.compile("[a-z][a-z0-9._:-]{0,127}");

    private PropertyWorkloadJwtDecoder() {
    }

    static JwtDecoder create(String issuer, String audience, String jwksUrl) {
        checkedUrl(issuer, "WORKLOAD_PROPERTY_ISSUER");
        if (audience.isBlank()) {
            throw new IllegalStateException("WORKLOAD_PROPERTY_AUDIENCE must be set");
        }
        var retriever = new DefaultResourceRetriever(2000, 2000, 64 * 1024, true) {
            @Override
            protected HttpURLConnection openHTTPConnection(URL url) throws IOException {
                var connection = super.openHTTPConnection(url);
                connection.setInstanceFollowRedirects(false);
                return connection;
            }
        };
        var source = JWKSourceBuilder.<SecurityContext>create(checkedUrl(jwksUrl, "WORKLOAD_PROPERTY_JWKS_URL"), retriever)
                .cache(JWKS_CACHE_TTL.toMillis(), Duration.ofSeconds(5).toMillis())
                .refreshAheadCache(false)
                .rateLimited(false)
                .outageTolerant(false)
                .build();
        var decoder = NimbusJwtDecoder.withJwkSource(source).jwsAlgorithm(SignatureAlgorithm.RS256)
                .jwtProcessorCustomizer(processor -> {
                    processor.setJWSTypeVerifier((type, context) -> {
                        if (type == null || !"at+jwt".equals(type.toString())) {
                            throw new BadJOSEException("Invalid workload token type");
                        }
                    });
                    var selector = processor.getJWSKeySelector();
                    processor.setJWSKeySelector((header, context) -> header.getKeyID() == null
                            || !IDENTIFIER.matcher(header.getKeyID()).matches()
                            ? List.of() : selector.selectJWSKeys(header, context));
                }).build();

        Clock clock = Clock.systemUTC();
        var times = new JwtTimestampValidator(CLOCK_SKEW);
        times.setClock(clock);
        times.setAllowEmptyExpiryClaim(false);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(times, new JwtIssuerValidator(issuer),
                jwt -> validateClaims(jwt, audience, clock)));
        return token -> {
            try {
                return decoder.decode(token);
            } catch (JwtException ex) {
                if (ex.getCause() instanceof KeySourceException) {
                    throw new JwtException("Workload verification keys are unavailable");
                }
                throw new BadJwtException("Invalid workload token");
            }
        };
    }

    private static OAuth2TokenValidatorResult validateClaims(Jwt jwt, String audience, Clock clock) {
        var issuedAt = jwt.getIssuedAt();
        var expiresAt = jwt.getExpiresAt();
        var notBefore = jwt.getNotBefore();
        if (!List.of(audience).equals(jwt.getAudience())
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

    private static URL checkedUrl(String value, String setting) {
        try {
            URI uri = URI.create(value);
            String host = uri.getHost();
            boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
            boolean secure = "https".equalsIgnoreCase(uri.getScheme())
                    || (loopback && "http".equalsIgnoreCase(uri.getScheme()));
            if (secure && host != null && uri.getUserInfo() == null
                    && uri.getQuery() == null && uri.getFragment() == null) {
                return uri.toURL();
            }
        } catch (IllegalArgumentException | MalformedURLException ex) {
            // Keep configuration values out of startup errors.
        }
        throw new IllegalStateException(setting + " must be an HTTPS URL (HTTP is allowed on loopback)");
    }
}
