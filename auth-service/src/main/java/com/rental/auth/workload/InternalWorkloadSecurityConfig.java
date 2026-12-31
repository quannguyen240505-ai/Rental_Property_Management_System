package com.rental.auth.workload;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import com.rental.auth.config.InternalServiceKeyFilter;
import com.rental.auth.controller.InternalCustomerNamesController;
import com.rental.auth.config.InternalServiceKeyFilter.Mode;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
class InternalWorkloadSecurityConfig {
    private static final PathPatternRequestMatcher INTROSPECTION =
            PathPatternRequestMatcher.pathPattern(HttpMethod.POST, "/internal/auth/introspect");
    private static final Set<String> CUSTOMER_NAME_CLIENTS = Set.of("property-customer-names");
    private static final Set<String> OWNER_CLIENTS = Set.of("property-owner-lookup", "billing-owner-lookup");
    private static final Set<String> INTROSPECTION_CLIENTS = Set.of("gateway-introspection", "billing-introspection",
            "payment-introspection", "property-introspection", "rental-introspection", "notification-introspection");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Bean
    @Order(2)
    SecurityFilterChain internalAuthEndpoints(HttpSecurity http, WorkloadProperties properties,
            ObjectProvider<WorkloadSigningKeys> keyProvider, @Value("${app.internal.service-key:}") String serviceKey,
            @Value("${app.internal.introspection-mode:LEGACY}") Mode mode) throws Exception {
        AuthenticationEntryPoint unauthorized = (request, response, exception) -> {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            writeError(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Valid service credentials are required");
        };
        var keys = keyProvider.getIfAvailable();
        JwtDecoder decoder = keys == null ? token -> { throw new BadJwtException("Workload authentication is disabled"); }
                : LocalWorkloadJwtDecoder.create(properties.issuer(), keys);
        var scopes = new JwtGrantedAuthoritiesConverter();
        scopes.setAuthoritiesClaimName("scope");
        var converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(scopes);

        return http.securityMatcher("/internal/auth", "/internal/auth/**")
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler((request, response, exception) ->
                                writeError(response, HttpStatus.FORBIDDEN, "ACCESS_DENIED", "Insufficient permissions")))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/internal/auth/owner").access((authentication, context) ->
                                new AuthorizationDecision(hasWorkloadAccess(authentication.get(), OWNER_CLIENTS, "auth.owner.read")))
                        .requestMatchers(HttpMethod.POST, InternalCustomerNamesController.PATH)
                        .access((authentication, context) -> new AuthorizationDecision(
                                hasWorkloadAccess(authentication.get(), CUSTOMER_NAME_CLIENTS, "auth.customer-names.read")))
                        .requestMatchers(INTROSPECTION).access((authentication, context) -> {
                            var caller = authentication.get();
                            return new AuthorizationDecision(caller.getAuthorities().contains(InternalServiceKeyFilter.INTROSPECTION_AUTHORITY)
                                    || hasWorkloadAccess(caller, INTROSPECTION_CLIENTS, "auth.tokens.introspect"));
                        })
                        .anyRequest().denyAll())
                .oauth2ResourceServer(server -> server.authenticationEntryPoint(unauthorized)
                        .jwt(jwt -> jwt.decoder(decoder).jwtAuthenticationConverter(converter)))
                .addFilterBefore(new InternalServiceKeyFilter(serviceKey, mode, INTROSPECTION, unauthorized),
                        BearerTokenAuthenticationFilter.class)
                .build();
    }

    private static boolean hasWorkloadAccess(Authentication caller, Set<String> clients, String scope) {
        return caller instanceof JwtAuthenticationToken && clients.contains(caller.getName())
                && caller.getAuthorities().stream().anyMatch(authority -> ("SCOPE_" + scope).equals(authority.getAuthority()));
    }

    private static void writeError(HttpServletResponse response, HttpStatus status, String code, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(JSON.writeValueAsString(Map.of("code", code, "message", message,
                "timestamp", Instant.now().toString())));
    }
}
