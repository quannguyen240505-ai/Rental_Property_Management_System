package com.rental.auth.workload;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(WorkloadProperties.class)
class WorkloadAuthConfig {
    @Bean
    @Order(1)
    SecurityFilterChain workloadEndpoints(HttpSecurity http) throws Exception {
        return http.securityMatcher("/oauth2/token", "/oauth2/jwks")
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .build();
    }

    @Bean
    @ConditionalOnProperty(name = "app.workload.enabled", havingValue = "true")
    WorkloadSigningKeys workloadSigningKeys(WorkloadProperties properties) {
        return WorkloadSigningKeys.load(properties.signing());
    }

    @Bean
    @ConditionalOnProperty(name = "app.workload.enabled", havingValue = "true")
    WorkloadTokens workloadTokens(WorkloadProperties properties, WorkloadSigningKeys signingKeys) {
        return new WorkloadTokens(properties, signingKeys, Clock.systemUTC());
    }
}
