package com.rental.ai.config;

import java.io.IOException;
import java.util.Map;

import com.rental.ai.controller.RoomSearchController;
import com.rental.ai.security.RoomWorkloadJwtDecoder;
import com.rental.ai.util.RoomJson;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
class RoomWorkloadSecurity {
    @Bean
    @Order(1)
    SecurityFilterChain roomWorkloadChain(HttpSecurity http,
            @Value("${app.ai.rooms.workload.issuer}") String issuer,
            @Value("${app.ai.rooms.workload.jwks-url}") String jwksUrl) throws Exception {
        JwtDecoder decoder = issuer.isBlank() && jwksUrl.isBlank()
                ? token -> { throw new BadJwtException("Room workload credentials are not configured"); }
                : RoomWorkloadJwtDecoder.create(issuer, jwksUrl);
        var authenticationFailure = (org.springframework.security.web.AuthenticationEntryPoint) (request, response, error) -> {
            if (error instanceof AuthenticationServiceException) {
                write(response, 503, "ROOM_SEARCH_JWKS_UNAVAILABLE");
            } else {
                response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
                write(response, 401, "ROOM_SEARCH_UNAUTHORIZED");
            }
        };
        return http.securityMatcher("/internal", "/internal/**")
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(authenticationFailure)
                        .accessDeniedHandler((request, response, error) -> write(response, 403, "ROOM_SEARCH_FORBIDDEN")))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.POST, RoomSearchController.SEARCH, RoomSearchController.RERANK)
                        .access((supplier, context) -> {
                            var authentication = supplier.get();
                            return new AuthorizationDecision(authentication instanceof JwtAuthenticationToken jwt
                                    && "property-ai-room-search".equals(jwt.getName())
                                    && "ai.rooms.search".equals(jwt.getToken().getClaims().get("scope")));
                        })
                        .anyRequest().denyAll())
                .oauth2ResourceServer(server -> server.authenticationEntryPoint(authenticationFailure)
                        .jwt(jwt -> jwt.decoder(decoder)))
                .build();
    }

    private static void write(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.getWriter().write(RoomJson.MAPPER.writeValueAsString(Map.of("code", code)));
    }
}
