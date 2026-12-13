package com.rental.rental.config;

import com.rental.rental.security.WorkloadJwtClaimsValidator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.web.SecurityFilterChain;

import java.time.Duration;

@Configuration
public class InternalWorkloadSecurityConfig {

    // Workload auth remains closed until explicitly enabled.
    @Bean
    @Order(1)
    @ConditionalOnProperty(prefix = "app.workload", name = "enabled", havingValue = "false", matchIfMissing = true)
    SecurityFilterChain disabledInternalChain(HttpSecurity http) throws Exception {
        return http
                .securityMatcher("/internal/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.anyRequest().denyAll())
                .build();
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.workload", name = "enabled", havingValue = "true")
    JwtDecoder workloadJwtDecoder(
            @Value("${app.workload.jwks-uri}") String jwksUri,
            @Value("${app.workload.issuer}") String issuer,
            @Value("${app.workload.allowed-client-id}") String clientId,
            @Value("${app.workload.audience:rental-service}") String audience) {

        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwksUri)
                .jwsAlgorithm(SignatureAlgorithm.RS256)
                .validateType(false)
                .build();
        JwtTimestampValidator time = new JwtTimestampValidator(Duration.ofSeconds(30));


        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<Jwt>(
                time,
                new JwtIssuerValidator(issuer),
                jwt -> jwt.getAudience().contains(audience)
                        ? org.springframework.security.oauth2.core.OAuth2TokenValidatorResult.success()
                        : org.springframework.security.oauth2.core.OAuth2TokenValidatorResult.failure(
                            new org.springframework.security.oauth2.core.OAuth2Error("invalid_token", "Invalid audience", null)),
                new WorkloadJwtClaimsValidator(clientId)
        ));
        return decoder;
    }

    @Bean
    @Order(1)
    @ConditionalOnProperty(prefix = "app.workload", name = "enabled", havingValue = "true")
    SecurityFilterChain enabledInternalChain(HttpSecurity http, JwtDecoder workloadJwtDecoder) throws Exception {
        return http
                .securityMatcher("/internal/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.GET, "/internal/properties/*/tenant-user-ids")
                            .hasAuthority("SCOPE_rental.tenants.read")
                        .anyRequest().denyAll())
                .oauth2ResourceServer(o -> o.jwt(j -> j.decoder(workloadJwtDecoder)))
                .build();
    }
}
