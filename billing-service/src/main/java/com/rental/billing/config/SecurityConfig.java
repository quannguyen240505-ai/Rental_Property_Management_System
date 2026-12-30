package com.rental.billing.config;

import java.io.IOException;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.authentication.OpaqueTokenAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;

@Configuration
public class SecurityConfig {

    @Bean
    public OpaqueTokenIntrospector tokenIntrospector(
            @Value("${auth.base-url:http://localhost:8081}") String baseUrl,
            @Value("${auth.service-key:}") String serviceKey,
            @Value("${BILLING_AUTH_INTROSPECTION_MODE:LEGACY}") String mode,
            @Value("${WORKLOAD_BILLING_INTROSPECTION_CLIENT_SECRET:}") String secret) {
        return switch (mode) {
            case "LEGACY" -> new AuthTokenIntrospector(baseUrl, serviceKey);
            case "TRANSITION" -> AuthTokenIntrospector.workload(baseUrl, secret);
            default -> throw new IllegalArgumentException("Invalid BILLING_AUTH_INTROSPECTION_MODE");
        };
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            OpaqueTokenIntrospector introspector) throws Exception {

        AuthenticationEntryPoint unauthorized =
                (request, response, exception) -> {
                    response.setHeader("WWW-Authenticate", "Bearer");
                    writeError(response, 401, "UNAUTHORIZED");
                };

        var provider = new OpaqueTokenAuthenticationProvider(introspector);
        var manager = new ProviderManager(provider);
        var bearerFilter = new BearerTokenAuthenticationFilter(manager);

        bearerFilter.setAuthenticationEntryPoint(unauthorized);
        bearerFilter.setAuthenticationFailureHandler(
                (request, response, exception) -> {
                    if (exception instanceof AuthenticationServiceException) {
                        writeError(response, 503, "AUTH_SERVICE_UNAVAILABLE");
                    } else {
                        unauthorized.commence(request, response, exception);
                    }
                });

        return http
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler((request, response, exception) ->
                                writeError(response, 403, "FORBIDDEN")))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR)
                        .permitAll()
                        .requestMatchers("/internal/payment-reservations", "/internal/payment-reservations/**",
                                "/internal/online-payment-applications", "/internal/online-payment-applications/**").denyAll()
                        .requestMatchers(HttpMethod.POST, "/api/settlements/*/complete", "/api/settlements/*/cancel").hasRole("OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/settlements/*/ledger",
                                "/api/settlements/*/ledger/progress").hasRole("OWNER")
                        .requestMatchers(HttpMethod.POST, "/api/settlements/*/ledger").hasRole("OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/settlements/*/execution").hasRole("OWNER")
                        .requestMatchers(HttpMethod.POST, "/api/settlements/*/execution").hasRole("OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/settlements/preview").hasRole("OWNER")
                        .requestMatchers(HttpMethod.POST, "/api/settlements/approve").hasRole("OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/settlements/drafts").hasRole("OWNER")
                        .requestMatchers(HttpMethod.PUT, "/api/settlements/drafts").hasRole("OWNER")
                        .requestMatchers(HttpMethod.GET, "/actuator/health")
                        .permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/meter-readings/meters",
                                "/api/meter-readings/boundaries/*/decision", "/api/invoices/rental-periods").hasRole("OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/invoices/rental-periods")
                        .hasAnyRole("OWNER", "STAFF")
                        .requestMatchers("/api/meter-readings", "/api/meter-readings/evidence/*", "/api/meter-readings/boundaries")
                        .hasAnyRole("OWNER", "STAFF")
                        .requestMatchers(HttpMethod.POST, "/api/invoices/*/manual-payments", "/api/invoices", "/api/invoices/*/issue", "/api/invoices/*/cancel")
                        .hasRole("OWNER")
                        .requestMatchers(HttpMethod.POST, "/api/invoices/*/payment-collections").hasRole("STAFF")
                        .requestMatchers(HttpMethod.POST, "/api/invoices/*/payment-collections/*/cash-handover").hasRole("STAFF")
                        .requestMatchers(HttpMethod.POST, "/api/invoices/*/payment-collections/*/cash-handover/confirm").hasRole("OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/invoices/*/payment-collections/*/cash-handover")
                        .hasAnyRole("OWNER", "STAFF")
                        .requestMatchers(HttpMethod.GET, "/api/invoices/*/payment-collections")
                        .hasAnyRole("OWNER", "STAFF")
                        .requestMatchers(HttpMethod.GET, "/api/invoices/*/payment-collections/**").hasRole("OWNER")
                        .requestMatchers(HttpMethod.POST, "/api/invoices/*/payment-collections/*/verify").hasRole("OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/invoices/*/manual-payments/*").hasRole("OWNER")
                        .requestMatchers(HttpMethod.PUT, "/api/invoices/*/partial-payment-approvals/*").hasRole("OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/invoices/*/partial-payment-approvals").hasRole("OWNER")
                        .requestMatchers(HttpMethod.POST, "/api/invoices/*/payment-extensions").hasRole("TENANT")
                        .requestMatchers(HttpMethod.POST, "/api/invoices/*/payment-extensions/*/approve",
                                "/api/invoices/*/payment-extensions/*/reject").hasRole("OWNER")
                        .requestMatchers(HttpMethod.GET, "/api/invoices/*/payment-extensions",
                                "/api/invoices/*/payment-extensions/details").hasAnyRole("OWNER", "TENANT")
                        .requestMatchers(HttpMethod.GET, "/api/invoices/me", "/api/debts/me").hasRole("TENANT")
                        .requestMatchers(HttpMethod.GET, "/api/invoices/*", "/api/invoices/*/payment-history")
                        .hasAnyRole("OWNER", "STAFF", "TENANT")
                        .requestMatchers(HttpMethod.GET, "/api/invoices", "/api/debts").hasAnyRole("OWNER", "STAFF")
                        .anyRequest()
                        .denyAll())
                .addFilterBefore(
                        bearerFilter, AnonymousAuthenticationFilter.class)
                .build();
    }

    private static void writeError(
            HttpServletResponse response,
            int status,
            String code) throws IOException {

        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("{\"code\":\"" + code + "\"}");
    }
}
