package com.rental.billing.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
class WorkloadSecurityConfig {
    private static final String RESERVATION = "/internal/payment-reservations/{paymentTransactionId}";
    private static final String APPLICATIONS = "/internal/online-payment-applications";
    private static final String RELEASE_SCOPE = "SCOPE_billing.reservations.release";
    private final JsonMapper json = JsonMapper.builder().build();

    @Bean
    @Order(1)
    SecurityFilterChain workloadSecurityFilterChain(HttpSecurity http,
            @Value("${billing.workload.internal-enabled:false}") boolean enabled,
            @Value("${billing.workload.issuer:}") String issuer,
            @Value("${billing.workload.audience:billing-service}") String audience,
            @Value("${billing.workload.jwks-url:}") String jwksUrl) throws Exception {
        http.securityMatcher("/internal", "/internal/**")
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(this::authenticationError)
                        .accessDeniedHandler((request, response, ex) -> writeError(response,
                                HttpStatus.FORBIDDEN, "FORBIDDEN", "Insufficient workload permissions")));

        if (!enabled) {
            return http.authorizeHttpRequests(auth -> auth.anyRequest().denyAll()).build();
        }

        var scopes = new JwtGrantedAuthoritiesConverter();
        scopes.setAuthoritiesClaimName("scope");
        var converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(scopes);
        var provider = new JwtAuthenticationProvider(WorkloadJwtDecoder.create(issuer, audience, jwksUrl));
        provider.setJwtAuthenticationConverter(converter);
        var bearer = new BearerTokenAuthenticationFilter(new ProviderManager(provider));
        bearer.setAuthenticationEntryPoint(this::authenticationError);
        bearer.setAuthenticationFailureHandler(this::authenticationError);

        return http.addFilterBefore(bearer, AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/internal/settlements/{settlementId}/verification").access((authentication, context) -> {
                            var principal = authentication.get();
                            return new AuthorizationDecision("billing-service".equals(audience)
                                    && "rental-billing-settlement".equals(principal.getName())
                                    && principal.getAuthorities().stream().anyMatch(grant ->
                                            "SCOPE_billing.settlements.read".equals(grant.getAuthority())));
                        })
                        .requestMatchers(HttpMethod.PUT, RESERVATION).hasAuthority("SCOPE_billing.reservations.reserve")
                        .requestMatchers(HttpMethod.GET, RESERVATION).hasAuthority("SCOPE_billing.reservations.read")
                        .requestMatchers(HttpMethod.POST, RESERVATION + "/prepare").hasAuthority("SCOPE_billing.reservations.prepare")
                        .requestMatchers(HttpMethod.POST, RESERVATION + "/release").access((authentication, context) -> {
                            var principal = authentication.get();
                            return new AuthorizationDecision("billing-service".equals(audience)
                                    && "payment-reconciliation".equals(principal.getName())
                                    && principal.getAuthorities().stream()
                                            .anyMatch(grant -> RELEASE_SCOPE.equals(grant.getAuthority())));
                        })
                        .requestMatchers(HttpMethod.POST, APPLICATIONS).hasAuthority("SCOPE_billing.ledger.apply")
                        .requestMatchers(HttpMethod.GET, APPLICATIONS + "/{eventId}").hasAuthority("SCOPE_billing.ledger.ack.read")
                        .anyRequest().denyAll())
                .build();
    }

    private void authenticationError(HttpServletRequest request, HttpServletResponse response,
                                     AuthenticationException ex) throws IOException {
        if (ex instanceof AuthenticationServiceException) {
            writeError(response, HttpStatus.SERVICE_UNAVAILABLE, "JWKS_UNAVAILABLE", "Workload verification is unavailable");
            return;
        }
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        writeError(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Authentication is required");
    }

    private void writeError(HttpServletResponse response, HttpStatus status, String code, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.getWriter().write(json.writeValueAsString(Map.of("code", code, "message", message,
                "status", status.value(), "timestamp", Instant.now().toString(), "traceId", UUID.randomUUID().toString())));
    }
}
