package com.rental.payment.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;

@Configuration(proxyBeanMethods = false)
class SettlementWorkloadSecurityConfig {
    @Bean
    @Order(1)
    SecurityFilterChain settlementWorkloadSecurityFilterChain(HttpSecurity http,
            @Value("${payment.workload.internal-enabled:false}") boolean enabled,
            @Value("${WORKLOAD_PAYMENT_HOLD_APPROVAL_ENABLED:false}") boolean holdApprovalEnabled,
            @Value("${payment.workload.issuer:}") String issuer,
            @Value("${payment.workload.jwks-url:}") String jwksUrl) throws Exception {
        http.securityMatcher("/internal", "/internal/**").csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable).formLogin(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
        if (!enabled && !holdApprovalEnabled) return http.authorizeHttpRequests(a -> a.anyRequest().denyAll()).build();
        var scopes = new JwtGrantedAuthoritiesConverter();
        scopes.setAuthoritiesClaimName("scope");
        var converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(scopes);
        var provider = new JwtAuthenticationProvider(WorkloadJwtDecoder.create(issuer, "payment-service", jwksUrl));
        provider.setJwtAuthenticationConverter(converter);
        var filter = new BearerTokenAuthenticationFilter(new ProviderManager(provider));
        return http.exceptionHandling(errors -> errors
                        .authenticationEntryPoint(new BearerTokenAuthenticationEntryPoint()))
                .addFilterBefore(filter, AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.GET, "/internal/room-holds/{holdId}/deposit-approval")
                        .access((auth, c) -> new AuthorizationDecision(holdApprovalEnabled
                                && allowed(auth.get(), "property-payment-hold-approval", "payment.room-hold-deposits.read")))
                        .requestMatchers(HttpMethod.PUT, "/internal/settlements/{settlementId}/payment-plan")
                        .access((auth, c) -> new AuthorizationDecision(enabled && allowed(auth.get(), "billing-settlement-payment", "payment.settlements.plan.write")))
                        .requestMatchers(HttpMethod.PUT, "/internal/settlements/{settlementId}/cancellation-fence")
                        .access((auth, c) -> new AuthorizationDecision(enabled && allowed(auth.get(), "billing-settlement-payment", "payment.settlements.cancel")))
                        .requestMatchers(HttpMethod.GET, "/internal/deposits/{receiptId}/verification")
                        .access((auth, c) -> new AuthorizationDecision(enabled && allowed(auth.get(), "billing-settlement-payment", "payment.deposits.read")))
                        .requestMatchers(HttpMethod.GET, "/internal/settlements/{settlementId}/payment-verification")
                        .access((auth, c) -> new AuthorizationDecision(
                                enabled && (allowed(auth.get(), "rental-payment-settlement", "payment.settlements.read")
                                || allowed(auth.get(), "billing-settlement-payment", "payment.refunds.read"))))
                        .anyRequest().denyAll()).build();
    }
    static boolean allowed(Authentication auth, String client, String scope) {
        return auth != null && auth.isAuthenticated() && client.equals(auth.getName())
                && auth.getAuthorities().stream().anyMatch(a -> ("SCOPE_" + scope).equals(a.getAuthority()));
    }
}