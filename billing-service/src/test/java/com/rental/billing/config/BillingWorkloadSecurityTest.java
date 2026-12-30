package com.rental.billing.config;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BillingWorkloadSecurityTest {
    private static final String ISSUER = "https://workload.test.invalid";
    private static final String AUDIENCE = "billing-service";
    private static final String SERVICE_KEY = "test-only-introspection-key-abcdefghijklmnopqrstuvwxyz";
    private static final String USER_ID = "11111111-1111-4111-8111-111111111111";
    private static final String CHECKOUT = "payment-checkout";
    private static final String RECONCILIATION = "payment-reconciliation";
    private static final String OUTBOX = "payment-outbox";
    private static final String RESERVE = "billing.reservations.reserve";
    private static final String READ = "billing.reservations.read";
    private static final String PREPARE = "billing.reservations.prepare";
    private static final String RELEASE = "billing.reservations.release";
    private static final String APPLY = "billing.ledger.apply";
    private static final String ACK = "billing.ledger.ack.read";
    private static final String RESERVATION = "/internal/payment-reservations/11111111-1111-4111-8111-111111111111";
    private static final String APPLICATION = "/internal/online-payment-applications";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AtomicReference<String> jwks = new AtomicReference<>();
    private final AtomicInteger jwksStatus = new AtomicInteger(200);
    private final AtomicInteger jwksCalls = new AtomicInteger();
    private final AtomicInteger introspections = new AtomicInteger();
    private HttpServer auth;
    private AnnotationConfigWebApplicationContext context;
    private MockMvc mvc;
    private RSAKey current;
    private RSAKey next;
    private String userToken;

    @BeforeAll
    void startAuthFixture() throws Exception {
        current = new RSAKeyGenerator(2048).keyID("current-key").generate();
        next = new RSAKeyGenerator(2048).keyID("next-key").generate();
        var legacy = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims(claims -> {
            claims.put("sub", USER_ID);
            claims.put("roles", List.of("ROLE_OWNER"));
        }));
        legacy.sign(new MACSigner("test-only-user-hmac-secret-abcdefghijklmnopqrstuvwxyz"));
        userToken = legacy.serialize();
        publish(current);

        auth = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        auth.createContext("/oauth2/jwks", exchange -> {
            jwksCalls.incrementAndGet();
            reply(exchange, jwksStatus.get(), jwks.get());
        });
        auth.createContext("/internal/auth/introspect", exchange -> {
            introspections.incrementAndGet();
            var body = JSON.readTree(exchange.getRequestBody().readAllBytes());
            boolean active = userToken.equals(body.get("token").asString())
                    && SERVICE_KEY.equals(exchange.getRequestHeaders().getFirst("X-Service-Key"));
            reply(exchange, 200, active ? JSON.writeValueAsString(Map.of("active", true, "userId", USER_ID,
                    "role", "OWNER", "expiresAt", Instant.now().plusSeconds(120).toString())) : "{\"active\":false}");
        });
        auth.start();
        context = startBilling(true, true);
        mvc = mvc(context);
    }

    @AfterAll
    void stopFixtures() {
        if (context != null) {
            context.close();
        }
        if (auth != null) {
            auth.stop(0);
        }
    }

    @ParameterizedTest
    @MethodSource("scopeMatrix")
    void enforcesScopesForAllClientsAndRoutes(String client, List<String> scopes, HttpMethod method,
                                              String path, String scope) throws Exception {
        var response = perform(mvc, method, path, token(client, String.join(" ", scopes)));
        if (scopes.contains(scope)) {
            response.andExpect(status().isOk()).andExpect(jsonPath("$.client").value(client))
                    .andExpect(jsonPath("$.authorities").value(org.hamcrest.Matchers.hasItem("SCOPE_" + scope)))
                    .andExpect(jsonPath("$.authorities").value(org.hamcrest.Matchers.not(
                            org.hamcrest.Matchers.hasItem(org.hamcrest.Matchers.startsWith("ROLE_")))));
        } else {
            assertError(response, 403, "FORBIDDEN");
        }
    }

    static Stream<Arguments> scopeMatrix() {
        record Operation(HttpMethod method, String path, String scope) {}
        var operations = List.of(new Operation(HttpMethod.PUT, RESERVATION, RESERVE),
                new Operation(HttpMethod.GET, RESERVATION, READ),
                new Operation(HttpMethod.POST, RESERVATION + "/prepare", PREPARE),
                new Operation(HttpMethod.POST, RESERVATION + "/release", RELEASE),
                new Operation(HttpMethod.POST, APPLICATION, APPLY),
                new Operation(HttpMethod.GET, APPLICATION + "/event-1", ACK));
        var clients = Map.of(CHECKOUT, List.of(RESERVE, READ, PREPARE), RECONCILIATION, List.of(READ, RELEASE),
                OUTBOX, List.of(APPLY, ACK));
        return clients.entrySet().stream().flatMap(client -> operations.stream().map(operation ->
                Arguments.of(client.getKey(), client.getValue(), operation.method(), operation.path(), operation.scope())));
    }

    @Test
    void releaseRequiresReconciliationIdentityAsWellAsScope() throws Exception {
        assertError(perform(mvc, HttpMethod.POST, RESERVATION + "/release", token(CHECKOUT, RELEASE)), 403, "FORBIDDEN");
        assertError(perform(mvc, HttpMethod.POST, RESERVATION + "/release", token(RECONCILIATION, READ)), 403, "FORBIDDEN");
    }

    @Test
    void releaseRequiresBillingAudienceEvenIfBillingIsConfiguredForAnotherAudience() throws Exception {
        String otherAudience = "different-service";
        String token = sign(current, JWSAlgorithm.RS256, "at+jwt", current.getKeyID(), claims -> {
            claims.put("sub", RECONCILIATION);
            claims.put("client_id", RECONCILIATION);
            claims.put("scope", RELEASE);
            claims.put("aud", List.of(otherAudience));
        });
        assertError(perform(mvc, HttpMethod.POST, RESERVATION + "/release", token), 401, "UNAUTHORIZED");
        try (var alternate = startBilling(true, true, otherAudience)) {
            assertError(perform(mvc(alternate), HttpMethod.POST, RESERVATION + "/release", token), 403, "FORBIDDEN");
        }
    }

    @Test
    void deniesUnlistedInternalMethodsAndPaths() throws Exception {
        var token = token(CHECKOUT, READ);
        assertError(perform(mvc, HttpMethod.PATCH, RESERVATION, token), 403, "FORBIDDEN");
        assertError(perform(mvc, HttpMethod.GET, "/internal/workload-test", token), 403, "FORBIDDEN");
    }

    @Test
    void deniesMissingInvalidAndUserTokensWithoutCallingUserIntrospection() throws Exception {
        int calls = introspections.get();
        assertError(perform(mvc, HttpMethod.GET, RESERVATION, null), 401, "UNAUTHORIZED");
        assertError(perform(mvc, HttpMethod.GET, RESERVATION, "invalid-token"), 401, "UNAUTHORIZED");
        assertError(perform(mvc, HttpMethod.GET, RESERVATION, userToken), 401, "UNAUTHORIZED");
        var request = request(HttpMethod.GET, RESERVATION).header("X-Service-Key", SERVICE_KEY)
                .header("X-User-Role", "OWNER").header("X-User-Id", USER_ID);
        assertError(mvc.perform(request), 401, "UNAUTHORIZED");
        assertThat(introspections.get()).isEqualTo(calls);
    }

    @Test
    void workloadBearerCannotAuthenticateToUserApi() throws Exception {
        String path = "/api/invoices/11111111-1111-4111-8111-111111111111";
        // The fixture has no invoice controller, so 404 proves that the OWNER
        // User JWT passed the real user authorization rules and reached MVC.
        perform(mvc, HttpMethod.GET, path, userToken).andExpect(status().isNotFound());
        perform(mvc, HttpMethod.GET, path, token(CHECKOUT, READ)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void defaultsToClosedEvenWithAValidTokenAndAHandler() throws Exception {
        try (var disabled = startBilling(false, true)) {
            int calls = jwksCalls.get();
            assertError(perform(mvc(disabled), HttpMethod.GET, RESERVATION, token(CHECKOUT, READ)), 401, "UNAUTHORIZED");
            assertThat(jwksCalls.get()).isEqualTo(calls);
        }
    }

    @Test
    void enablingAuthenticationDoesNotCreateProductionHandlers() throws Exception {
        try (var enabledWithoutFixtures = startBilling(true, false)) {
            perform(mvc(enabledWithoutFixtures), HttpMethod.GET, RESERVATION, token(CHECKOUT, READ))
                    .andExpect(status().isNotFound());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"iss", "aud", "sub", "client_id", "scope", "iat", "exp", "jti"})
    void mandatoryClaimsCannotBeOmitted(String claim) throws Exception {
        assertRejected(sign(current, JWSAlgorithm.RS256, "at+jwt", current.getKeyID(), claims -> claims.remove(claim)));
    }

    @ParameterizedTest
    @MethodSource("invalidClaims")
    void rejectsInvalidClaims(String caseName, Consumer<Map<String, Object>> changes) throws Exception {
        assertRejected(sign(current, JWSAlgorithm.RS256, "at+jwt", current.getKeyID(), changes));
    }

    static Stream<Arguments> invalidClaims() {
        return Stream.of(change("wrong issuer", claims -> claims.put("iss", "https://other.test.invalid")),
                change("wrong audience", claims -> claims.put("aud", List.of("different-service"))),
                change("multiple audiences", claims -> claims.put("aud", List.of(AUDIENCE, "different-service"))),
                change("expired beyond clock skew", claims -> claims.put("exp", Date.from(Instant.now().minusSeconds(45)))),
                change("future issue time", claims -> claims.put("iat", Date.from(Instant.now().plusSeconds(60)))),
                change("expires before issued", claims -> claims.put("exp", Date.from(Instant.now().minusSeconds(150)))),
                change("future not-before", claims -> claims.put("nbf", Date.from(Instant.now().plusSeconds(60)))),
                change("invalid lifetime", claims -> claims.put("exp", Date.from(Instant.now().plusSeconds(3600)))),
                change("identity mismatch", claims -> claims.put("client_id", RECONCILIATION)),
                change("blank jti", claims -> claims.put("jti", " ")),
                change("wildcard scope", claims -> claims.put("scope", "billing.*")),
                change("mis-typed scope", claims -> claims.put("scope", List.of(READ))),
                change("user roles", claims -> claims.put("roles", List.of("ROLE_OWNER"))));
    }

    private static Arguments change(String name, Consumer<Map<String, Object>> claims) {
        return Arguments.of(name, claims);
    }

    @Test
    void permitsClockSkewWithinThirtySeconds() throws Exception {
        String skewed = sign(current, JWSAlgorithm.RS256, "at+jwt", current.getKeyID(),
                claims -> claims.put("exp", Date.from(Instant.now().minusSeconds(15))));
        perform(mvc, HttpMethod.GET, RESERVATION, skewed).andExpect(status().isOk());
    }

    @Test
    void rejectsNoneOtherAlgorithmsBadTypeMissingKidAndWrongSignature() throws Exception {
        assertRejected(new PlainJWT(claims(claims -> {})).serialize());
        assertRejected(sign(current, JWSAlgorithm.RS512, "at+jwt", current.getKeyID(), claims -> {}));
        assertRejected(sign(current, JWSAlgorithm.RS256, "JWT", current.getKeyID(), claims -> {}));
        assertRejected(sign(current, JWSAlgorithm.RS256, "at+jwt", null, claims -> {}));
        assertRejected(sign(current, JWSAlgorithm.RS256, "at+jwt", "unregistered-key", claims -> {}));
        assertRejected(sign(next, JWSAlgorithm.RS256, "at+jwt", current.getKeyID(), claims -> {}));
    }

    @Test
    void refreshesJwksOnNewKidAndVerifiesBothKeysInTheTransition() throws Exception {
        try (var rotating = startBilling(true, true)) {
            var rotationMvc = mvc(rotating);
            String oldToken = token(CHECKOUT, READ);
            perform(rotationMvc, HttpMethod.GET, RESERVATION, oldToken).andExpect(status().isOk());
            publish(current, next);
            String newToken = sign(next, JWSAlgorithm.RS256, "at+jwt", next.getKeyID(), claims -> {});
            perform(rotationMvc, HttpMethod.GET, RESERVATION, newToken).andExpect(status().isOk());
            perform(rotationMvc, HttpMethod.GET, RESERVATION, oldToken).andExpect(status().isOk());
        } finally {
            publish(current);
        }
    }

    @Test
    void jwksOutageFailsClosedForColdOrUnknownKeyAndKeepsValidCachedKey() throws Exception {
        try (var cached = startBilling(true, true); var cold = startBilling(true, true)) {
            var cachedMvc = mvc(cached);
            String known = token(CHECKOUT, READ);
            perform(cachedMvc, HttpMethod.GET, RESERVATION, known).andExpect(status().isOk());
            jwksStatus.set(503);
            assertError(perform(mvc(cold), HttpMethod.GET, RESERVATION, known), 503, "JWKS_UNAVAILABLE");
            var unknown = sign(next, JWSAlgorithm.RS256, "at+jwt", next.getKeyID(), claims -> {});
            assertError(perform(cachedMvc, HttpMethod.GET, RESERVATION, unknown), 503, "JWKS_UNAVAILABLE");
            int calls = jwksCalls.get();
            perform(cachedMvc, HttpMethod.GET, RESERVATION, known).andExpect(status().isOk());
            assertThat(jwksCalls.get()).isEqualTo(calls);
        } finally {
            jwksStatus.set(200);
        }
    }

    private void assertRejected(String token) throws Exception {
        assertError(perform(mvc, HttpMethod.GET, RESERVATION, token), 401, "UNAUTHORIZED");
    }

    private static void assertError(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.status").value(status))
                .andExpect(jsonPath("$.code").value(code)).andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(response -> {
                    var error = JSON.readTree(response.getResponse().getContentAsString());
                    assertThat(error.propertyNames()).containsOnly("code", "message", "status", "timestamp", "traceId");
                    Instant.parse(error.get("timestamp").asString());
                    UUID.fromString(error.get("traceId").asString());
                });
    }

    private void publish(RSAKey... keys) {
        jwks.set(new JWKSet(List.of(keys)).toString(true));
    }

    private AnnotationConfigWebApplicationContext startBilling(boolean enabled, boolean internalFixture) {
        return startBilling(enabled, internalFixture, AUDIENCE);
    }

    private AnnotationConfigWebApplicationContext startBilling(boolean enabled, boolean internalFixture, String audience) {
        var web = new AnnotationConfigWebApplicationContext();
        web.setServletContext(new MockServletContext());
        String base = "http://127.0.0.1:" + auth.getAddress().getPort();
        Map<String, Object> configuration = new LinkedHashMap<>(Map.of("auth.base-url", base, "auth.service-key", SERVICE_KEY));
        if (enabled) {
            configuration.put("billing.workload.internal-enabled", true);
            configuration.put("billing.workload.issuer", ISSUER);
            configuration.put("billing.workload.audience", audience);
            configuration.put("billing.workload.jwks-url", base + "/oauth2/jwks");
        }
        web.getEnvironment().getPropertySources().addFirst(new MapPropertySource("workload-test", configuration));
        web.register(TestWebConfig.class);
        if (internalFixture) {
            web.register(InternalFixture.class);
        }
        web.refresh();
        return web;
    }

    private static MockMvc mvc(AnnotationConfigWebApplicationContext web) {
        return MockMvcBuilders.webAppContextSetup(web).addFilters(web.getBean(FilterChainProxy.class)).build();
    }

    private static ResultActions perform(MockMvc mvc, HttpMethod method, String path, String token) throws Exception {
        var request = request(method, path);
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return mvc.perform(request);
    }

    private String token(String client, String scope) throws Exception {
        return sign(current, JWSAlgorithm.RS256, "at+jwt", current.getKeyID(), claims -> {
            claims.put("sub", client);
            claims.put("client_id", client);
            claims.put("scope", scope);
        });
    }

    private static String sign(RSAKey key, JWSAlgorithm alg, String typ, String kid,
                               Consumer<Map<String, Object>> changes) throws Exception {
        var header = new JWSHeader.Builder(alg).type(new JOSEObjectType(typ)).keyID(kid).build();
        var token = new SignedJWT(header, claims(changes));
        token.sign(new RSASSASigner(key));
        return token.serialize();
    }

    private static JWTClaimsSet claims(Consumer<Map<String, Object>> changes) {
        Instant now = Instant.now();
        var claims = new LinkedHashMap<String, Object>(Map.of("iss", ISSUER, "aud", List.of(AUDIENCE),
                "sub", CHECKOUT, "client_id", CHECKOUT, "iat", Date.from(now.minusSeconds(60)),
                "exp", Date.from(now.plusSeconds(240)), "scope", READ, "jti", UUID.randomUUID().toString()));
        changes.accept(claims);
        var builder = new JWTClaimsSet.Builder();
        claims.forEach(builder::claim);
        return builder.build();
    }

    private static void reply(HttpExchange exchange, int status, String payload) throws IOException {
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, WorkloadSecurityConfig.class, UserFixture.class})
    static class TestWebConfig {
    }

    @RestController
    static class UserFixture {
        @GetMapping("/api/workload-test/user")
        String user(Authentication authentication) {
            return authentication.getName();
        }
    }

    @RestController
    static class InternalFixture {
        @RequestMapping({"/internal/payment-reservations/{transactionId}", "/internal/payment-reservations/{transactionId}/prepare",
                "/internal/payment-reservations/{transactionId}/release", "/internal/online-payment-applications",
                "/internal/online-payment-applications/{eventId}", "/internal/workload-test"})
        Map<String, Object> authorized(Authentication authentication) {
            return Map.of("client", authentication.getName(), "authorities",
                    authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList());
        }
    }
}
