package com.rental.auth.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.List;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

public final class InternalServiceKeyFilter extends OncePerRequestFilter {
    public static final SimpleGrantedAuthority INTROSPECTION_AUTHORITY =
            new SimpleGrantedAuthority("LEGACY_AUTH_INTROSPECTION");
    private static final String SERVICE_KEY_HEADER = "X-Service-Key";

    private final byte[] expectedKey;
    private final Mode mode;
    private final PathPatternRequestMatcher introspection;
    private final AuthenticationEntryPoint unauthorized;

    public InternalServiceKeyFilter(String configuredKey, Mode mode,
                                    PathPatternRequestMatcher introspection, AuthenticationEntryPoint unauthorized) {
        this.expectedKey = mode == Mode.WORKLOAD_ONLY ? new byte[0] : configuredKey.getBytes(StandardCharsets.UTF_8);
        if (mode != Mode.WORKLOAD_ONLY && expectedKey.length < 32) {
            throw new IllegalStateException(
                    "AUTH_INTERNAL_SERVICE_KEY must be at least 32 UTF-8 bytes");
        }
        this.mode = mode;
        this.introspection = introspection;
        this.unauthorized = unauthorized;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {

        var serviceKeys = headers(request, SERVICE_KEY_HEADER);
        var authorization = headers(request, HttpHeaders.AUTHORIZATION);
        boolean introspectionRequest = introspection.matches(request);
        boolean keyAllowed = introspectionRequest && mode != Mode.WORKLOAD_ONLY;

        if (serviceKeys.size() > 1 || authorization.size() > 1
                || (!serviceKeys.isEmpty() && (!keyAllowed || !authorization.isEmpty()))) {
            unauthorized.commence(request, response, new BadCredentialsException("Invalid service credentials"));
            return;
        }

        if (keyAllowed && (mode == Mode.LEGACY || authorization.isEmpty())) {
            if (serviceKeys.isEmpty()
                    || !MessageDigest.isEqual(expectedKey, serviceKeys.getFirst().getBytes(StandardCharsets.UTF_8))) {
                writeInvalidServiceKey(response);
                return;
            }
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    "legacy-introspection", null, List.of(INTROSPECTION_AUTHORITY)));
            SecurityContextHolder.setContext(context);
        }
        filterChain.doFilter(request, response);
    }

    private static List<String> headers(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        return values == null ? List.of() : Collections.list(values);
    }

    private static void writeInvalidServiceKey(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"code\":\"INVALID_SERVICE_KEY\",\"message\":\"Invalid internal service credentials\"}");
    }

    public enum Mode {
        LEGACY, TRANSITION, WORKLOAD_ONLY
    }
}
