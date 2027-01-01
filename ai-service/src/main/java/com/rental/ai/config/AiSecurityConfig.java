package com.rental.ai.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.rental.ai.controller.ChatController;
import com.rental.ai.integration.TimedRestClient;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods = false)
class AiSecurityConfig {
    private static final PathPatternRequestMatcher CHAT = PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.POST, ChatController.CHAT_PATH);
    private static final PathPatternRequestMatcher DOCUMENTS = PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.GET, ChatController.DOCUMENTS_PATH);

    @Bean
    @Order(2)
    SecurityFilterChain security(HttpSecurity http, @Value("${app.auth.base-url}") String baseUrl,
            @Value("${app.auth.internal-service-key}") String serviceKey) throws Exception {
        if (serviceKey.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("AUTH_INTERNAL_SERVICE_KEY must contain at least 32 UTF-8 bytes");
        }
        RestClient auth = TimedRestClient.builder(baseUrl, Duration.ofSeconds(3))
                .defaultHeader("X-Service-Key", serviceKey).build();
        return http.csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health", "/actuator/info").permitAll()
                        .requestMatchers(CHAT, DOCUMENTS).authenticated()
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, failure) -> unauthorized(response)))
                .addFilterBefore(new UserJwtFilter(auth), UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    private static void unauthorized(HttpServletResponse response) {
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
    }

    private static final class UserJwtFilter extends OncePerRequestFilter {
        private final RestClient auth;
        private final DefaultBearerTokenResolver bearerTokens = new DefaultBearerTokenResolver();

        private UserJwtFilter(RestClient auth) {
            this.auth = auth;
        }

        @Override
        protected boolean shouldNotFilter(HttpServletRequest request) {
            return !CHAT.matches(request) && !DOCUMENTS.matches(request);
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String token;
            try {
                token = bearerTokens.resolve(request);
            } catch (OAuth2AuthenticationException error) {
                unauthorized(response);
                return;
            }
            if (token == null) {
                unauthorized(response);
                return;
            }

            UserToken user;
            try {
                user = auth.post().uri("/internal/auth/introspect").contentType(MediaType.APPLICATION_JSON)
                        .body(new IntrospectionRequest(token)).retrieve().body(UserToken.class);
            } catch (RestClientException error) {
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                return;
            }
            if (user == null || (user.active() && (user.userId() == null || user.expiresAt() == null))) {
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                return;
            }
            if (!user.active() || !user.expiresAt().isAfter(Instant.now())) {
                unauthorized(response);
                return;
            }

            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(user.userId(), null, List.of()));
            SecurityContextHolder.setContext(context);
            chain.doFilter(request, response);
        }
    }

    private record IntrospectionRequest(String token) {}

    private record UserToken(boolean active, UUID userId, Instant expiresAt) {}
}
