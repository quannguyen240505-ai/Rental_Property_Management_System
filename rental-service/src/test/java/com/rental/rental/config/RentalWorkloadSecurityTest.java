package com.rental.rental.config;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import com.rental.rental.controller.InternalTenantRoleVerifierController;
import com.rental.rental.service.TenantRoleVerifier;
import com.rental.rental.service.TenantRoleVerifier.ReasonCode;
import com.rental.rental.service.TenantRoleVerifier.Verification;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RentalWorkloadSecurityTest {
    private static final String ISSUER =
            "https://workload.test.invalid";
    private static final String AUDIENCE =
            "rental-service";
    /*
     * Test-only client identity.
     * This is not the production Billing client registration.
     */
    private static final String CLIENT =
            "billing-settlement-rental";
    private static final String BASE =
            "/internal/contracts/"
            + "11111111-1111-4111-8111-111111111111";
    private static final String HOLD =
            BASE + "/deposit-holds/"
            + "22222222-2222-4222-8222-222222222222";
    private static final String OPERATION =
            BASE + "/finance-operations/"
            + "33333333-3333-4333-8333-333333333333";
    private record Route(
            HttpMethod method,
            String path,
            String scope
    ) {}
    private static final List<Route> ROUTES = List.of(
            new Route(
                    HttpMethod.GET,
                    BASE + "/checkout-context",
                    "rental.settlement.read"),
            new Route(
                    HttpMethod.GET,
                    BASE + "/deposit-balance",
                    "rental.settlement.read"),
            new Route(
                    HttpMethod.PUT,
                    HOLD,
                    "rental.settlement.allocate"),
            new Route(
                    HttpMethod.POST,
                    HOLD + "/apply",
                    "rental.settlement.allocate"),
            new Route(
                    HttpMethod.POST,
                    HOLD + "/release",
                    "rental.settlement.allocate"),
            new Route(
                    HttpMethod.POST,
                    BASE + "/finance-completion",
                    "rental.settlement.complete"),
            new Route(
                    HttpMethod.GET,
                    OPERATION,
                    "rental.settlement.read")
    );
    private static final String RECIPIENT_CLIENT =
            "property-rental-lookup";
    private static final String ROLE_VERIFIER = "auth-rental-role-verifier";
    private static final String ROLE_SCOPE = "rental.tenant-role.verify";
    private static final UUID TARGET = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final UUID CONTRACT = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    private static final String ROLE_REQUEST = """
            {"targetUserId":"%s","contractId":"%s"}
            """.formatted(TARGET, CONTRACT);
    private static final Route RECIPIENT_ROUTE =
            new Route(
                    HttpMethod.GET,
                    "/internal/properties/"
                    + "44444444-4444-4444-8444-444444444444"
                    + "/tenant-user-ids",
                    "rental.tenants.read");
    private RSAKey key;
    private RSAKey wrongKey;
    private HttpServer jwksServer;
    private AnnotationConfigWebApplicationContext context;
    private MockMvc mvc;
    @BeforeAll
    void setup() throws Exception {
        key = new RSAKeyGenerator(2048)
                .keyID("rental-test-key")
                .generate();
        wrongKey = new RSAKeyGenerator(2048)
                .keyID("different-key")
                .generate();
        byte[] publicKeys = new JWKSet(
                key.toPublicJWK())
                .toString()
                .getBytes(StandardCharsets.UTF_8);
        jwksServer = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0),
                0
        );
        jwksServer.createContext(
                "/oauth2/jwks",
                exchange -> {
                    exchange.getResponseHeaders().set(
                            "Content-Type",
                            "application/json");
                    exchange.sendResponseHeaders(
                            200,
                            publicKeys.length);
                    try (var output =
                                 exchange.getResponseBody()) {
                        output.write(publicKeys);
                    }
                });
        jwksServer.createContext("/unavailable", exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        jwksServer.start();
        context = startContext(true, true);
        mvc = createMvc(context);
    }
    @AfterAll
    void cleanup() {
        if (context != null) {
            context.close();
        }
        if (jwksServer != null) {
            jwksServer.stop(0);
        }
    }
    @Test
    void allowsCorrectCallerAndScopeForAllSevenRoutes()
            throws Exception {
        for (Route route : ROUTES) {
            perform(
                    mvc,
                    route,
                    token(CLIENT, route.scope()))
                    .andExpect(status().isOk())
                    .andExpect(content().string("AUTHORIZED"));
        }
    }
    @Test
    void rejectsIncorrectScopeForEveryRoute()
            throws Exception {
        for (Route route : ROUTES) {
            perform(
                    mvc,
                    route,
                    token(CLIENT, "rental.unrelated.read"))
                    .andExpect(status().isForbidden());
        }
    }
    @Test
    void rejectsWrongCallerEvenWithCorrectScope()
            throws Exception {
        for (Route route : ROUTES) {
            perform(
                    mvc,
                    route,
                    token("other-service", route.scope()))
                    .andExpect(status().isForbidden());
        }
    }
    @Test
    void rejectsMissingMalformedAndHeaderOnlyAuthentication()
            throws Exception {
        Route route = ROUTES.getFirst();
        perform(mvc, route, null)
                .andExpect(status().isUnauthorized());
        perform(mvc, route, "invalid-token")
                .andExpect(status().isUnauthorized());
        mvc.perform(
                request(route.method(), route.path())
                        .header("X-Service-Key", "test-only")
                        .header("X-User-Role", "OWNER")
                        .header("X-User-Id", UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
    }
    @Test
    void rejectsWrongIssuerAudienceAndExpiredTokens()
            throws Exception {
        Route route = ROUTES.getFirst();
        String wrongIssuer = sign(
                key, "at+jwt",
                claims -> claims.put(
                        "iss", "https://other.test.invalid"));
        String wrongAudience = sign(
                key, "at+jwt",
                claims -> claims.put(
                        "aud", List.of("billing-service")));
        String expired = sign(
                key, "at+jwt",
                claims -> {
                    claims.put(
                            "iat",
                            Date.from(
                                    Instant.now().minusSeconds(300)));
                    claims.put(
                            "exp",
                            Date.from(
                                    Instant.now().minusSeconds(60)));
                });
        for (String invalid : List.of(
                wrongIssuer,
                wrongAudience,
                expired)) {
            perform(mvc, route, invalid)
                    .andExpect(status().isUnauthorized());
        }
    }
    @Test
    void rejectsWrongSignatureUserRolesAndIdentityMismatch()
            throws Exception {
        Route route = ROUTES.getFirst();
        String wrongSignature = sign(
                wrongKey, "at+jwt",
                claims -> {});
        String userRole = sign(
                key, "at+jwt",
                claims -> claims.put(
                        "roles", List.of("ROLE_OWNER")));
        String userType = sign(
                key, "JWT",
                claims -> {});
        String wrongIdentity = sign(
                key, "at+jwt",
                claims -> claims.put(
                        "client_id", "other-service"));
        for (String invalid : List.of(
                wrongSignature,
                userRole,
                userType,
                wrongIdentity)) {
            perform(mvc, route, invalid)
                    .andExpect(status().isUnauthorized());
        }
    }
    @Test
    void deniesUnlistedRoutesAndHttpMethods()
            throws Exception {
        String valid = token(
                CLIENT,
                "rental.settlement.read");
        mvc.perform(
                request(
                        HttpMethod.DELETE,
                        BASE + "/checkout-context")
                        .header(
                                "Authorization",
                                "Bearer " + valid))
                .andExpect(status().isForbidden());
        mvc.perform(
                request(
                        HttpMethod.GET,
                        BASE + "/unknown")
                        .header(
                                "Authorization",
                                "Bearer " + valid))
                .andExpect(status().isForbidden());
    }
    @Test
    void disabledInternalSecurityNeverAllowsAccess()
            throws Exception {
        try (var disabled = startContext(false)) {
            var disabledMvc = createMvc(disabled);
            perform(
                    disabledMvc,
                    ROUTES.getFirst(),
                    token(
                            CLIENT,
                            ROUTES.getFirst().scope()))
                    .andExpect(status().isUnauthorized());
        }
    }
    @Test
    void recipientCallerCanReadTenantRecipients()
            throws Exception {
        perform(
                mvc,
                RECIPIENT_ROUTE,
                token(RECIPIENT_CLIENT, RECIPIENT_ROUTE.scope()))
                .andExpect(status().isOk());
    }
    @Test
    void billingCannotReadTenantRecipientsEvenWithRecipientScope()
            throws Exception {
        perform(
                mvc,
                RECIPIENT_ROUTE,
                token(CLIENT, RECIPIENT_ROUTE.scope()))
                .andExpect(status().isForbidden());
    }
    @Test
    void recipientCallerCannotAccessAnyFinanceRoute()
            throws Exception {
        for (Route route : ROUTES) {
            perform(
                    mvc,
                    route,
                    token(RECIPIENT_CLIENT, route.scope()))
                    .andExpect(status().isForbidden());
        }
    }
    @Test
    void oldFinanceScopesAreRejected()
            throws Exception {
        var oldScopes = List.of(
                "rental.checkout.read",
                "rental.deposits.read",
                "rental.deposits.hold",
                "rental.deposits.apply",
                "rental.deposits.release",
                "rental.finance.complete",
                "rental.finance.ack.read");
        for (int i = 0; i < ROUTES.size(); i++) {
            perform(
                    mvc,
                    ROUTES.get(i),
                    token(CLIENT, oldScopes.get(i)))
                    .andExpect(status().isForbidden());
        }
    }
    @Test
    void settlementScopesCannotEscalatePrivileges()
            throws Exception {
        var scopes = List.of(
                "rental.settlement.read",
                "rental.settlement.allocate",
                "rental.settlement.complete");
        for (Route route : ROUTES) {
            for (String scope : scopes) {
                if (!route.scope().equals(scope)) {
                    perform(
                            mvc,
                            route,
                            token(CLIENT, scope))
                            .andExpect(status().isForbidden());
                }
            }
        }
    }
    @Test
    void recipientScopeIsRequired()
            throws Exception {
        perform(
                mvc,
                RECIPIENT_ROUTE,
                token(
                        RECIPIENT_CLIENT,
                        "rental.settlement.read"))
                .andExpect(status().isForbidden());
    }

    @Test
    void tenantRoleVerificationReturnsTheDocumentedReadOnlyResponse() throws Exception {
        TenantRoleVerifier verifier = context.getBean(TenantRoleVerifier.class);
        UUID profile = UUID.randomUUID();
        UUID activation = UUID.randomUUID();
        UUID occupancy = UUID.randomUUID();
        Instant verifiedAt = Instant.parse("2026-12-24T05:00:00.123456Z");
        when(verifier.verify(TARGET, CONTRACT)).thenReturn(new Verification(true, TARGET, CONTRACT, profile, 9L,
                activation, occupancy, verifiedAt, ReasonCode.ELIGIBLE));

        verifyRole(mvc, token(ROLE_VERIFIER, ROLE_SCOPE), ROLE_REQUEST)
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.eligible").value(true))
                .andExpect(jsonPath("$.targetUserId").value(TARGET.toString()))
                .andExpect(jsonPath("$.contractId").value(CONTRACT.toString()))
                .andExpect(jsonPath("$.tenantProfileId").value(profile.toString()))
                .andExpect(jsonPath("$.activationOperationId").value(activation.toString()))
                .andExpect(jsonPath("$.occupancyId").value(occupancy.toString()))
                .andExpect(jsonPath("$.contractVersion").value(9))
                .andExpect(jsonPath("$.verifiedAt").value(verifiedAt.toString()))
                .andExpect(jsonPath("$.reasonCode").value("ELIGIBLE"));
    }

    @Test
    void tenantRoleVerificationRejectsMissingUserAndWrongAudienceTokens() throws Exception {
        var verifier = context.getBean(TenantRoleVerifier.class);
        clearInvocations(verifier);
        verifyRole(mvc, null, ROLE_REQUEST).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        String ordinaryUser = sign(key, "JWT", claims -> claims.put("role", "CUSTOMER"));
        String wrongAudience = sign(key, "at+jwt", claims -> {
            claims.put("aud", List.of("auth-service"));
            claims.put("sub", ROLE_VERIFIER);
            claims.put("client_id", ROLE_VERIFIER);
            claims.put("scope", ROLE_SCOPE);
        });
        for (String jwt : List.of(ordinaryUser, wrongAudience, "malformed")) {
            verifyRole(mvc, jwt, ROLE_REQUEST).andExpect(status().isUnauthorized());
        }
        verifyNoInteractions(verifier);
    }

    @Test
    void tenantRoleVerificationRequiresBothCallerAndScopeAndGrantsNoOtherAccess() throws Exception {
        var verifier = context.getBean(TenantRoleVerifier.class);
        clearInvocations(verifier);
        verifyRole(mvc, token(CLIENT, ROLE_SCOPE), ROLE_REQUEST).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        for (String invalidScope : List.of(
                "rental.tenant-role", "other." + ROLE_SCOPE, ROLE_SCOPE + ".extra",
                ROLE_SCOPE + " rental.tenants.read", "rental.tenants.read " + ROLE_SCOPE,
                ROLE_SCOPE + " " + ROLE_SCOPE)) {
            verifyRole(mvc, token(ROLE_VERIFIER, invalidScope), ROLE_REQUEST)
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        }
        perform(mvc, RECIPIENT_ROUTE, token(ROLE_VERIFIER, RECIPIENT_ROUTE.scope()))
                .andExpect(status().isForbidden());
        for (Route route : ROUTES) {
            perform(mvc, route, token(ROLE_VERIFIER, route.scope())).andExpect(status().isForbidden());
        }
        verifyNoInteractions(verifier);
    }

    @Test
    void tenantRoleVerificationRejectsInvalidRequestBeforeReadingEvidence() throws Exception {
        var verifier = context.getBean(TenantRoleVerifier.class);
        clearInvocations(verifier);
        String jwt = token(ROLE_VERIFIER, ROLE_SCOPE);
        String zero = "00000000-0000-0000-0000-000000000000";
        for (String invalid : List.of("", "{", "{}", ROLE_REQUEST.replace(TARGET.toString(), "1-1-1-1-1"),
                ROLE_REQUEST.replace(CONTRACT.toString(), "not-a-uuid"),
                ROLE_REQUEST.replace(TARGET.toString(), zero),
                ROLE_REQUEST.replace(CONTRACT.toString(), zero))) {
            verifyRole(mvc, jwt, invalid).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        verifyNoInteractions(verifier);
    }

    @Test
    void tenantRoleVerificationReturnsStableNegativeConflictAndUnavailableCodes() throws Exception {
        var verifier = context.getBean(TenantRoleVerifier.class);
        reset(verifier);
        String jwt = token(ROLE_VERIFIER, ROLE_SCOPE);
        for (ReasonCode reason : List.of(ReasonCode.CONTRACT_NOT_FOUND, ReasonCode.CONTRACT_NOT_ACTIVE,
                ReasonCode.TENANT_IDENTITY_MISMATCH, ReasonCode.ACTIVATION_NOT_CONFIRMED)) {
            when(verifier.verify(TARGET, CONTRACT)).thenReturn(negative(reason));
            verifyRole(mvc, jwt, ROLE_REQUEST).andExpect(status().isOk())
                    .andExpect(jsonPath("$.eligible").value(false))
                    .andExpect(jsonPath("$.reasonCode").value(reason.name()))
                    .andExpect(jsonPath("$.tenantProfileId").doesNotExist());
        }
        when(verifier.verify(TARGET, CONTRACT)).thenReturn(negative(ReasonCode.OCCUPANCY_EVIDENCE_CONFLICT));
        verifyRole(mvc, jwt, ROLE_REQUEST).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OCCUPANCY_EVIDENCE_CONFLICT"));
        when(verifier.verify(TARGET, CONTRACT)).thenThrow(new DataAccessResourceFailureException("test detail"));
        verifyRole(mvc, jwt, ROLE_REQUEST).andExpect(status().isServiceUnavailable())
                .andExpect(content().json("{\"code\":\"SERVICE_UNAVAILABLE\"}"));
        reset(verifier);
    }

    @Test
    void tenantRoleVerificationDefaultsOffWithoutRemovingOtherWorkloadPermissions() throws Exception {
        try (var disabled = startContext(true)) {
            MockMvc client = createMvc(disabled);
            verifyRole(client, token(ROLE_VERIFIER, ROLE_SCOPE), ROLE_REQUEST)
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
            perform(client, RECIPIENT_ROUTE, token(RECIPIENT_CLIENT, RECIPIENT_ROUTE.scope()))
                    .andExpect(status().isOk());
            verifyNoInteractions(disabled.getBean(TenantRoleVerifier.class));
        }
    }

    @Test
    void tenantRoleVerificationUsesServiceUnavailableWhenJwksCannotBeRead() throws Exception {
        try (var outage = startContext(true, true, "/unavailable")) {
            MockMvc client = createMvc(outage);
            verifyRole(client, token(ROLE_VERIFIER, ROLE_SCOPE), ROLE_REQUEST)
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
            perform(client, RECIPIENT_ROUTE, token(RECIPIENT_CLIENT, RECIPIENT_ROUTE.scope()))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("JWKS_UNAVAILABLE"));
            verifyNoInteractions(outage.getBean(TenantRoleVerifier.class));
        }
    }

    private ResultActions verifyRole(MockMvc client, String token, String body) throws Exception {
        var builder = request(HttpMethod.POST, InternalTenantRoleVerifierController.PATH)
                .contentType(MediaType.APPLICATION_JSON).content(body);
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return client.perform(builder);
    }

    private static Verification negative(ReasonCode reason) {
        return new Verification(false, null, null, null, null, null, null, null, reason);
    }

    private String token(
            String clientId,
            String scope
    ) throws Exception {
        return sign(
                key,
                "at+jwt",
                claims -> {
                    claims.put("sub", clientId);
                    claims.put("client_id", clientId);
                    claims.put("scope", scope);
                });
    }
    private String sign(
            RSAKey signingKey,
            String type,
            Consumer<Map<String, Object>> changes
    ) throws Exception {
        Instant now = Instant.now();
        var claims = new LinkedHashMap<String, Object>();
        claims.put("iss", ISSUER);
        claims.put("aud", List.of(AUDIENCE));
        claims.put("sub", CLIENT);
        claims.put("client_id", CLIENT);
        claims.put("scope", "rental.settlement.read");
        claims.put("iat", Date.from(now.minusSeconds(10)));
        claims.put("exp", Date.from(now.plusSeconds(240)));
        claims.put("jti", UUID.randomUUID().toString());
        changes.accept(claims);
        var builder = new JWTClaimsSet.Builder();
        claims.forEach(builder::claim);
        var header = new JWSHeader.Builder(
                JWSAlgorithm.RS256)
                .type(new JOSEObjectType(type))
                .keyID(key.getKeyID())
                .build();
        var jwt = new SignedJWT(
                header,
                builder.build());
        jwt.sign(new RSASSASigner(signingKey));
        return jwt.serialize();
    }
    private AnnotationConfigWebApplicationContext
            startContext(boolean enabled) {
        return startContext(enabled, false);
    }

    private AnnotationConfigWebApplicationContext startContext(boolean enabled, boolean roleEnabled) {
        return startContext(enabled, roleEnabled, "/oauth2/jwks");
    }

    private AnnotationConfigWebApplicationContext startContext(boolean enabled, boolean roleEnabled, String jwksPath) {
        var web =
                new AnnotationConfigWebApplicationContext();
        web.setServletContext(
                new MockServletContext());
        var properties =
                new LinkedHashMap<String, Object>();
        properties.put(
                "rental.workload.internal-enabled",
                enabled);
        if (roleEnabled) {
            properties.put("rental.tenant-role-verifier.enabled", true);
        }
        if (enabled) {
            properties.put(
                    "rental.workload.issuer",
                    ISSUER);
            properties.put(
                    "rental.workload.billing-client-id",
                    CLIENT);
            properties.put(
                    "rental.workload.jwks-url",
                    "http://127.0.0.1:"
                            + jwksServer.getAddress().getPort()
                            + jwksPath);
        }
        web.getEnvironment()
                .getPropertySources()
                .addFirst(
                        new MapPropertySource(
                                "rental-workload-test",
                                properties));
        web.register(TestWebConfig.class);
        web.refresh();
        return web;
    }
    private MockMvc createMvc(
            AnnotationConfigWebApplicationContext web) {
        return MockMvcBuilders
                .webAppContextSetup(web)
                .addFilters(
                        web.getBean(FilterChainProxy.class))
                .build();
    }
    private ResultActions perform(
            MockMvc client,
            Route route,
            String token
    ) throws Exception {
        var builder = request(
                route.method(),
                route.path());
        if (token != null) {
            builder.header(
                    "Authorization",
                    "Bearer " + token);
        }
        return client.perform(builder);
    }
    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    @Import({
            WorkloadSecurityConfig.class,
            InternalTenantRoleVerifierController.class,
            InternalFixture.class
    })
    static class TestWebConfig {
        @Bean
        TenantRoleVerifier tenantRoleVerifier() {
            return mock(TenantRoleVerifier.class);
        }
    }
    @RestController
    @TestComponent
    static class InternalFixture {
        @RequestMapping({
                "/internal/contracts/{contractId}/**",
                "/internal/properties/{propertyId}/tenant-user-ids"
        })
        String authorized() {
            return "AUTHORIZED";
        }
    }
}
