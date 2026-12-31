package com.rental.rental.config;

import com.rental.rental.security.BearerTokenFilter;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    @Order(2)
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            BearerTokenFilter bearerTokenFilter
    ) throws Exception {

        return http
                .csrf(AbstractHttpConfigurer::disable)

                .sessionManagement(session ->
                        session.sessionCreationPolicy(
                                SessionCreationPolicy.STATELESS
                        )
                )

                .authorizeHttpRequests(auth -> auth

                        // Allow internal error dispatches
                        // so HTTP 409/503 are not replaced by 403
                        .dispatcherTypeMatchers(DispatcherType.ERROR)
                        .permitAll()

                        // Health check does not require JWT
                        .requestMatchers(
                                "/actuator/health",
                                "/actuator/info"
                        ).permitAll()

                        // Tenant Profile: OWNER only
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/tenant-profiles"
                        ).hasRole("OWNER")

                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/tenant-profiles/**"
                        ).hasRole("OWNER")

                        // Create contract: OWNER only
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/contracts"
                        ).hasRole("OWNER")

                        // Edit eligible DRAFT contract: OWNER only
                        .requestMatchers(
                                HttpMethod.PATCH,
                                "/api/contracts/*"
                        ).hasRole("OWNER")

                        // Cancel eligible DRAFT contract: OWNER only
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/contracts/*/cancel"
                        ).hasRole("OWNER")

                        // List contracts: OWNER or STAFF
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/contracts"
                        ).hasAnyRole("OWNER", "STAFF")

                        // Settlement: OWNER only
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/contracts/*/settlement"
                        ).hasRole("OWNER")

                        .requestMatchers(HttpMethod.GET, "/api/contracts/*/deposits").hasRole("OWNER")

                        // Contract details: OWNER or STAFF
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/contracts/**"
                        ).hasAnyRole("OWNER", "STAFF")

                        // Applicable fees pricing
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/contracts/*/applicable-fees/preview",
                                "/api/contracts/*/applicable-fees/confirm"
                        ).hasAnyRole("OWNER", "STAFF")
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/contracts/*/deposits",
                                "/api/contracts/*/deposits/topups"
                        ).hasRole("OWNER")
                        // Activate contract: OWNER only
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/contracts/*/activate"
                        ).hasRole("OWNER")

                        // Checkout: OWNER only
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/contracts/*/checkout"
                        ).hasRole("OWNER")


                        // Record occupancy: OWNER or STAFF with property access
                        .requestMatchers(
                                 HttpMethod.POST,
                                 "/api/contracts/*/occupancy"
                        ).hasAnyRole("OWNER", "STAFF")


                        // Close occupancy: OWNER or STAFF with property access
                        .requestMatchers(
                                HttpMethod.PATCH,
                                "/api/contracts/*/occupancy/*/close"
                        ).hasAnyRole("OWNER", "STAFF")


                        // Certify occupancy: OWNER only
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/contracts/*/billing-context/*/certify"
                        ).        hasRole("OWNER")

                        // Create subsequent billing periods: OWNER only
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/contracts/*/billing-periods"
                        ).hasRole("OWNER")

                        // Deny all other API requests
                        .anyRequest().denyAll()
                )

                .addFilterBefore(
                        bearerTokenFilter,
                        UsernamePasswordAuthenticationFilter.class
                )

                .build();
    }

    // Prevent duplicate BearerTokenFilter registration
    @Bean
    public FilterRegistrationBean<BearerTokenFilter>
    bearerTokenFilterRegistration(BearerTokenFilter filter) {

        FilterRegistrationBean<BearerTokenFilter> registration =
                new FilterRegistrationBean<>(filter);

        registration.setEnabled(false);
        return registration;
    }
}
