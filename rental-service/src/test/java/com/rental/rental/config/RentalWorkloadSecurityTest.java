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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpMethod;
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
        jwksServer.start();
        context = startContext(true);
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
        var web =
                new AnnotationConfigWebApplicationContext();
        web.setServletContext(
                new MockServletContext());
        var properties =
                new LinkedHashMap<String, Object>();
        properties.put(
                "rental.workload.internal-enabled",
                enabled);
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
                            + "/oauth2/jwks");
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
            InternalFixture.class
    })
    static class TestWebConfig {}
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
