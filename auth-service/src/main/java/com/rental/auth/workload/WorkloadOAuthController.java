package com.rental.auth.workload;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.jwt.JwtEncodingException;
import org.springframework.security.web.authentication.www.BasicAuthenticationConverter;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class WorkloadOAuthController {
    private static final Set<String> UNSUPPORTED_PARAMETERS = Set.of(
            "client_id", "client_secret", "client_assertion", "client_assertion_type", "resource");
    private final BasicAuthenticationConverter basic = new BasicAuthenticationConverter();
    private final Optional<WorkloadTokens> tokens;

    WorkloadOAuthController(Optional<WorkloadTokens> tokens) {
        this.tokens = tokens;
    }

    @PostMapping("/oauth2/token")
    ResponseEntity<Map<String, Object>> token(HttpServletRequest request) {
        var form = readForm(request);
        String grantType = parameter(form, "grant_type");
        if (grantType == null || grantType.isBlank()) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_REQUEST);
        }
        if (!"client_credentials".equals(grantType)) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.UNSUPPORTED_GRANT_TYPE);
        }

        WorkloadTokens issuer = tokens.orElseThrow(
                () -> new OAuth2AuthenticationException(OAuth2ErrorCodes.TEMPORARILY_UNAVAILABLE));
        var credentials = credentials(request);
        return tokenResponse(HttpStatus.OK).body(issuer.issue(credentials.id(), credentials.secret(),
                parameter(form, "audience"), parameter(form, "scope")));
    }

    @GetMapping("/oauth2/jwks")
    ResponseEntity<Map<String, Object>> jwks() {
        if (tokens.isEmpty()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore()).build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)))
                .contentType(MediaType.APPLICATION_JSON).body(tokens.get().jwks());
    }

    @ExceptionHandler(OAuth2AuthenticationException.class)
    ResponseEntity<Map<String, Object>> oauthError(OAuth2AuthenticationException ex) {
        String error = ex.getError().getErrorCode();
        if (OAuth2ErrorCodes.INVALID_CLIENT.equals(error)) {
            return tokenResponse(HttpStatus.UNAUTHORIZED).header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"workload\"")
                    .body(Map.of("error", error));
        }
        HttpStatus status = OAuth2ErrorCodes.TEMPORARILY_UNAVAILABLE.equals(error)
                ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.BAD_REQUEST;
        return tokenResponse(status).body(Map.of("error", error));
    }

    @ExceptionHandler(JwtEncodingException.class)
    ResponseEntity<Map<String, Object>> signingUnavailable() {
        return tokenResponse(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("error", OAuth2ErrorCodes.TEMPORARILY_UNAVAILABLE));
    }

    private static Map<String, String[]> readForm(HttpServletRequest request) {
        try {
            MediaType type = MediaType.parseMediaType(request.getContentType());
            if (request.getQueryString() != null || !MediaType.APPLICATION_FORM_URLENCODED.equalsTypeAndSubtype(type)
                    || (type.getCharset() != null && !StandardCharsets.UTF_8.equals(type.getCharset()))) {
                throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_REQUEST);
            }
            request.setCharacterEncoding(StandardCharsets.UTF_8);
            var parameters = request.getParameterMap();
            if (parameters.entrySet().stream().anyMatch(entry -> entry.getKey().isBlank()
                    || entry.getValue().length != 1 || UNSUPPORTED_PARAMETERS.contains(entry.getKey()))) {
                throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_REQUEST);
            }
            return parameters;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_REQUEST);
        }
    }

    private ClientCredentials credentials(HttpServletRequest request) {
        try {
            var headers = request.getHeaders(HttpHeaders.AUTHORIZATION);
            if (headers != null && headers.hasMoreElements()) {
                String header = headers.nextElement().trim();
                if (!headers.hasMoreElements() && header.regionMatches(true, 0, "Basic ", 0, 6)) {
                    var authentication = basic.convert(request);
                    if (authentication != null) {
                        return new ClientCredentials(URLDecoder.decode(authentication.getName(), StandardCharsets.UTF_8),
                                URLDecoder.decode((String) authentication.getCredentials(), StandardCharsets.UTF_8));
                    }
                }
            }
        } catch (IllegalArgumentException | BadCredentialsException ex) {
            // Use the same OAuth error for all invalid Basic credentials.
        }
        throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
    }

    private static String parameter(Map<String, String[]> form, String name) {
        return form.containsKey(name) ? form.get(name)[0] : null;
    }

    private static ResponseEntity.BodyBuilder tokenResponse(HttpStatus status) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore()).header(HttpHeaders.PRAGMA, "no-cache");
    }

    private record ClientCredentials(String id, String secret) {
        @Override
        public String toString() {
            return "ClientCredentials[id=" + id + "]";
        }
    }
}
