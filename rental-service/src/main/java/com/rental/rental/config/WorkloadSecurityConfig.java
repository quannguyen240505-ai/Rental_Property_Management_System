package com.rental.rental.config;
import com.rental.rental.controller.InternalTenantRoleVerifierController;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import java.io.IOException;
import java.util.regex.Pattern;
@Configuration(proxyBeanMethods = false)
public class WorkloadSecurityConfig {
    private static final String BASE =
            "/internal/contracts/{contractId}";
    private static final String HOLD =
            BASE + "/deposit-holds/{settlementId}";
    private static final String AUDIENCE =
            "rental-service";
    private static final Pattern CLIENT_ID =
            Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    @Bean
    @ConditionalOnProperty(
            name = "rental.workload.internal-enabled",
            havingValue = "true")
    JwtDecoder workloadJwtDecoder(
            @Value("${rental.workload.issuer:}")
                    String issuer,
            @Value("${rental.workload.jwks-url:}")
                    String jwksUrl) {
        return WorkloadJwtDecoder.create(
                issuer, AUDIENCE, jwksUrl);
    }
    @Bean
    @Order(1)
    SecurityFilterChain workloadSecurityFilterChain(
            HttpSecurity http,
            @Value("${rental.workload.internal-enabled:false}")
                    boolean enabled,
            @Value("${rental.workload.billing-client-id:billing-settlement-rental}")
                    String billingClientId,
            ObjectProvider<JwtDecoder> decoders
    ) throws Exception {
        http.securityMatcher("/internal", "/internal/**")
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session ->
                        session.sessionCreationPolicy(
                                SessionCreationPolicy.STATELESS))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(
                                this::authenticationError)
                        .accessDeniedHandler(
                                (request, response, ex) ->
                                        writeError(
                                                response,
                                                HttpStatus.FORBIDDEN,
                                                "FORBIDDEN",
                                                "Insufficient workload permissions")));
        if (!enabled) {
            return http.authorizeHttpRequests(auth ->
                    auth.anyRequest().denyAll())
                    .build();
        }
        if (!CLIENT_ID.matcher(billingClientId).matches()) {
            throw new IllegalStateException(
                    "Rental workload Billing client ID must be configured");
        }
        var scopes = new JwtGrantedAuthoritiesConverter();
        scopes.setAuthoritiesClaimName("scope");
        scopes.setAuthorityPrefix("SCOPE_");
        var converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(scopes);
        var decoder = decoders.getIfAvailable();
        if (decoder == null) {
            throw new IllegalStateException(
                    "Workload JWT decoder is required");
        }
        var provider = new JwtAuthenticationProvider(decoder);
        provider.setJwtAuthenticationConverter(converter);
        var bearer = new BearerTokenAuthenticationFilter(
                new ProviderManager(provider));
        bearer.setAuthenticationEntryPoint(
                this::authenticationError);
        bearer.setAuthenticationFailureHandler(
                this::authenticationError);
        return http
                .addFilterBefore(
                        bearer,
                        AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                HttpMethod.POST,
                                InternalTenantRoleVerifierController.PATH)
                        .access(requireCaller(
                                "auth-rental-role-verifier",
                                "rental.tenant-role.verify",
                                true))
                        .requestMatchers(
                                HttpMethod.GET,
                                BASE + "/checkout-context")
                        .access(requireCaller(
                                billingClientId,
                                "rental.settlement.read"))
                        .requestMatchers(
                                HttpMethod.GET,
                                BASE + "/deposit-balance")
                        .access(requireCaller(
                                billingClientId,
                                "rental.settlement.read"))
                        .requestMatchers(
                                HttpMethod.PUT,
                                HOLD)
                        .access(requireCaller(
                                billingClientId,
                                "rental.settlement.allocate"))
                        .requestMatchers(
                                HttpMethod.POST,
                                HOLD + "/apply")
                        .access(requireCaller(
                                billingClientId,
                                "rental.settlement.allocate"))
                        .requestMatchers(
                                HttpMethod.POST,
                                HOLD + "/release")
                        .access(requireCaller(
                                billingClientId,
                                "rental.settlement.allocate"))
                        .requestMatchers(
                                HttpMethod.POST,
                                BASE + "/finance-completion")
                        .access(requireCaller(
                                billingClientId,
                                "rental.settlement.complete"))
                        .requestMatchers(
                                HttpMethod.GET,
                                BASE + "/finance-operations/{operationId}")
                        .access(requireCaller(
                                billingClientId,
                                "rental.settlement.read"))
                        .requestMatchers(
                                HttpMethod.GET,
                                "/internal/properties/{propertyId}/tenant-user-ids")
                        .access(requireCaller(
                                "property-rental-lookup",
                                "rental.tenants.read"))
                        .anyRequest().denyAll())
                .build();
    }
    private static AuthorizationManager<RequestAuthorizationContext>
            requireCaller(
                    String clientId,
                    String scope) {
        return requireCaller(clientId, scope, false);
    }

    private static AuthorizationManager<RequestAuthorizationContext>
            requireCaller(String clientId, String scope, boolean exactScope) {
        return (authentication, context) -> {
            var principal = authentication.get();
            boolean allowed =
                    principal instanceof JwtAuthenticationToken jwt
                    && jwt.isAuthenticated()
                    && clientId.equals(jwt.getName())
                    && clientId.equals(
                            jwt.getToken().getClaimAsString(
                                    "client_id"))
                    && (exactScope
                        ? scope.equals(jwt.getToken().getClaims().get("scope"))
                        : jwt.getAuthorities().stream().anyMatch(
                            authority ->
                                    ("SCOPE_" + scope).equals(
                                            authority.getAuthority())));
            return new AuthorizationDecision(allowed);
        };
    }
    private void authenticationError(
            HttpServletRequest request,
            HttpServletResponse response,
            AuthenticationException exception
    ) throws IOException {
        if (exception instanceof AuthenticationServiceException) {
            boolean tenantRoleVerification = request.getRequestURI()
                    .equals(request.getContextPath() + InternalTenantRoleVerifierController.PATH);
            writeError(
                    response,
                    HttpStatus.SERVICE_UNAVAILABLE,
                    tenantRoleVerification ? "SERVICE_UNAVAILABLE" : "JWKS_UNAVAILABLE",
                    "Workload verification is unavailable");
            return;
        }
        response.setHeader(
                HttpHeaders.WWW_AUTHENTICATE,
                "Bearer");
        writeError(
                response,
                HttpStatus.UNAUTHORIZED,
                "UNAUTHORIZED",
                "Authentication is required");
    }
    private void writeError(
            HttpServletResponse response,
            HttpStatus status,
            String code,
            String message
    ) throws IOException {
        response.setStatus(status.value());
        response.setContentType(
                "application/json;charset=UTF-8");
        response.setHeader(
                HttpHeaders.CACHE_CONTROL,
                "no-store");
        response.getWriter().write(
                "{\"code\":\"" + code
                + "\",\"message\":\"" + message
                + "\",\"status\":" + status.value()
                + "}"
        );
    }
}
