package com.rental.property.auth;

import com.rental.property.controller.RoomSearchSnapshotController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.DispatcherType;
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
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
public class PropertyWorkloadSecurityConfig {
    private static final String ROOM_IDS = "/internal/properties/{propertyId}/room-ids";
    private static final String PRICING = "/internal/properties/{propertyId}/pricing";
    private static final String OCCUPANCY_HISTORY = "/internal/properties/{propertyId}/occupancy-history";
    private static final String CLIENT = "rental-property-lookup";
    private static final String SCOPE = "SCOPE_property.rooms.read";
    private final JsonMapper json = JsonMapper.builder().build();

    @Bean
    @Order(1)
    SecurityFilterChain workloadSecurityFilterChain(HttpSecurity http,
            @Value("${WORKLOAD_PROPERTY_INTERNAL_ENABLED:false}") boolean enabled,
            @Value("${WORKLOAD_PROPERTY_LIFECYCLE_ENABLED:false}") boolean lifecycleEnabled,
            @Value("${WORKLOAD_PROPERTY_ISSUER:}") String issuer,
            @Value("${WORKLOAD_PROPERTY_JWKS_URL:}") String jwksUrl) throws Exception {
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
        var provider = new JwtAuthenticationProvider(PropertyWorkloadJwtDecoder.create(issuer, "property-service", jwksUrl));
        provider.setJwtAuthenticationConverter(converter);
        var bearer = new BearerTokenAuthenticationFilter(new ProviderManager(provider));
        bearer.setAuthenticationEntryPoint(this::authenticationError);
        bearer.setAuthenticationFailureHandler(this::authenticationError);

        return http.addFilterBefore(bearer, AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, RoomSearchSnapshotController.PATH).access((authentication, context) ->
                                new AuthorizationDecision(authentication.get() instanceof JwtAuthenticationToken jwt
                                        && "ai-property-room-sync".equals(jwt.getName())
                                        && "property.rooms.search-snapshot.read".equals(jwt.getToken().getClaims().get("scope"))))
                        .requestMatchers(HttpMethod.GET, ROOM_IDS).access((authentication, context) -> {
                            var principal = authentication.get();
                            return new AuthorizationDecision(CLIENT.equals(principal.getName())
                                    && principal.getAuthorities().stream()
                                            .anyMatch(grant -> SCOPE.equals(grant.getAuthority())));
                        })
                        .requestMatchers(HttpMethod.GET, OCCUPANCY_HISTORY).access((authentication, context) -> {
                            var principal = authentication.get();
                            return new AuthorizationDecision(CLIENT.equals(principal.getName())
                                    && principal instanceof org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken jwt
                                    && "property.occupancy-history.read".equals(
                                            jwt.getToken().getClaims().get("scope")));
                        })
                        .requestMatchers(HttpMethod.GET, PRICING).access((authentication, context) -> {
                            var principal = authentication.get();
                            return new AuthorizationDecision("rental-property-pricing".equals(principal.getName())
                                    && principal.getAuthorities().stream().anyMatch(grant ->
                                            "SCOPE_property.pricing.read".equals(grant.getAuthority())));
                        })
                        .requestMatchers(HttpMethod.POST, "/internal/rooms/{roomId}/occupy", "/internal/rooms/{roomId}/release")
                        .access((authentication, context) -> {
                            var principal = authentication.get();
                            return new AuthorizationDecision(lifecycleEnabled
                                    && "rental-property-lifecycle".equals(principal.getName())
                                    && principal.getAuthorities().stream().anyMatch(grant ->
                                            "SCOPE_property.rooms.write".equals(grant.getAuthority())));
                        })
                        .anyRequest().denyAll())
                .build();
    }

    /** Keep existing MVC user-token introspection and public catalog behavior unchanged.
     * Do not install a JWT bearer filter on these routes.
     */
    @Bean
    @Order(2)
    SecurityFilterChain existingApiChain(HttpSecurity http) throws Exception {
        return http.csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/internal", "/internal/**").denyAll()
                        .anyRequest().permitAll())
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
