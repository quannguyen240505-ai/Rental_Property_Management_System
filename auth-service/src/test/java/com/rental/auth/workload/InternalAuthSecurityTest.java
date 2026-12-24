package com.rental.auth.workload;

import java.time.Instant;
import java.util.Date;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.rental.auth.config.InternalServiceKeyFilter.Mode;
import com.rental.auth.config.SecurityConfig;
import com.rental.auth.controller.InternalAuthController;
import com.rental.auth.controller.UsersController;
import com.rental.auth.dto.response.UserResponse;
import com.rental.auth.entity.AppUser;
import com.rental.auth.enums.Role;
import com.rental.auth.enums.UserStatus;
import com.rental.auth.exception.ApiExceptionHandler;
import com.rental.auth.repository.UserRepository;
import com.rental.auth.service.OwnerLookupService;
import com.rental.auth.service.TokenIntrospectionService;
import com.rental.auth.service.UserManagementService;
import com.rental.auth.service.TenantRolePromotionService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import tools.jackson.databind.json.JsonMapper;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InternalAuthSecurityTest {
    private static final String ISSUER = "https://workload.test.invalid";
    private static final String USER_ISSUER = "rental-property-auth";
    private static final String SERVICE_KEY_HEADER = "X-Service-Key";
    private static final String SERVICE_KEY = "fixture-only-service-key-abcdefghijklmnopqrstuvwxyz";
    private static final String OWNER = "/internal/auth/owner";
    private static final String INTROSPECTION = "/internal/auth/introspect";
    private static final String OWNER_CLIENT = "property-owner-lookup";
    private static final String INTROSPECTION_CLIENT = "gateway-introspection";
    private static final String OWNER_READ = "auth.owner.read";
    private static final String INTROSPECT = "auth.tokens.introspect";
    private static final UUID USER_ID = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final UUID OWNER_ID = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Map<Mode, Fixture> fixtures = new EnumMap<>(Mode.class);
    private RSAKey activeKey;
    private RSAKey oldKey;

    @BeforeAll
    void startContexts() throws Exception {
        activeKey = new RSAKeyGenerator(2048).keyID("active-test-key").generate();
        oldKey = new RSAKeyGenerator(2048).keyID("old-test-key").generate();
        var keys = new WorkloadSigningKeys(activeKey, new JWKSet(List.of(activeKey.toPublicJWK(), oldKey.toPublicJWK())));
        for (Mode mode : Mode.values()) {
            fixtures.put(mode, startContext(mode, keys));
        }
    }

    @BeforeEach
    void resetUsers() {
        for (Fixture fixture : fixtures.values()) {
            reset(fixture.users());
            when(fixture.users().findById(USER_ID)).thenReturn(Optional.of(account(USER_ID, Role.CUSTOMER, UserStatus.ACTIVE)));
        }
    }

    @AfterAll
    void closeContexts() {
        fixtures.values().forEach(Fixture::close);
    }

    @ParameterizedTest
    @ValueSource(strings = {"property-owner-lookup", "billing-owner-lookup"})
    void ownerLookupReturnsOnlyTheActiveOwnerUuid(String client) throws Exception {
        var fixture = fixtures.get(Mode.LEGACY);
        var locked = account(UUID.randomUUID(), Role.OWNER, UserStatus.LOCKED);
        when(fixture.users().findAllByRole(Role.OWNER)).thenReturn(List.of(locked, account(OWNER_ID, Role.OWNER, UserStatus.ACTIVE)));

        fixture.mvc().perform(bearer(get(OWNER), workloadToken(client, OWNER_READ)))
                .andExpect(status().isOk())
                .andExpect(content().json(JSON.writeValueAsString(Map.of("ownerUserId", OWNER_ID)), JsonCompareMode.STRICT));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void ownerLookupReturnsNotFoundWhenNoOwnerIsActive(boolean onlyLocked) throws Exception {
        var fixture = fixtures.get(Mode.LEGACY);
        var owner = account(OWNER_ID, Role.OWNER, UserStatus.LOCKED);
        when(fixture.users().findAllByRole(Role.OWNER)).thenReturn(onlyLocked ? List.of(owner) : List.of());

        assertError(fixture.mvc().perform(bearer(get(OWNER), workloadToken(OWNER_CLIENT, OWNER_READ))), 404, "OWNER_NOT_FOUND");
    }

    @Test
    void ownerLookupRejectsConflictingActiveOwners() throws Exception {
        var fixture = fixtures.get(Mode.LEGACY);
        when(fixture.users().findAllByRole(Role.OWNER)).thenReturn(List.of(account(OWNER_ID, Role.OWNER, UserStatus.ACTIVE),
                account(UUID.randomUUID(), Role.OWNER, UserStatus.ACTIVE)));

        assertError(fixture.mvc().perform(bearer(get(OWNER), workloadToken(OWNER_CLIENT, OWNER_READ))), 409, "OWNER_DATA_CONFLICT");
    }

    @Test
    void ownerLookupRejectsMissingCredentialsUserBearerAndServiceKey() throws Exception {
        var fixture = fixtures.get(Mode.TRANSITION);
        assertError(fixture.mvc().perform(get(OWNER)), 401, "UNAUTHORIZED");
        assertError(fixture.mvc().perform(bearer(get(OWNER), fixture.validUserToken())), 401, "UNAUTHORIZED");
        assertError(fixture.mvc().perform(get(OWNER).header(SERVICE_KEY_HEADER, SERVICE_KEY)), 401, "UNAUTHORIZED");
        verifyNoInteractions(fixture.users());
    }

    @ParameterizedTest
    @CsvSource({"gateway-introspection,auth.owner.read", "property-owner-lookup,auth.tokens.introspect"})
    void ownerLookupRequiresBothIdentityAndScope(String client, String scope) throws Exception {
        var fixture = fixtures.get(Mode.TRANSITION);
        assertError(fixture.mvc().perform(bearer(get(OWNER), workloadToken(client, scope))), 403, "ACCESS_DENIED");
        verifyNoInteractions(fixture.users());
    }

    @Test
    void acceptsTheRetainedRotationKey() throws Exception {
        var fixture = fixtures.get(Mode.WORKLOAD_ONLY);
        when(fixture.users().findAllByRole(Role.OWNER)).thenReturn(List.of(account(OWNER_ID, Role.OWNER, UserStatus.ACTIVE)));
        String token = sign(oldKey, JWSAlgorithm.RS256, "at+jwt", oldKey.getKeyID(), claims(OWNER_CLIENT, OWNER_READ));
        fixture.mvc().perform(bearer(get(OWNER), token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.ownerUserId").value(OWNER_ID.toString()));
    }

    @Test
    void refusesWorkloadBearerWithoutLocalVerificationKeys() throws Exception {
        try (var fixture = startContext(Mode.WORKLOAD_ONLY, null)) {
            assertError(fixture.mvc().perform(bearer(get(OWNER), workloadToken(OWNER_CLIENT, OWNER_READ))), 401, "UNAUTHORIZED");
            assertError(fixture.mvc().perform(bearer(introspect(fixture.validUserToken()),
                    workloadToken(INTROSPECTION_CLIENT, INTROSPECT))), 401, "UNAUTHORIZED");
            verifyNoInteractions(fixture.users());
        }
    }

    @ParameterizedTest
    @CsvSource({
            "LEGACY,KEY,200,active", "LEGACY,NONE,401,INVALID_SERVICE_KEY",
            "LEGACY,BAD_KEY,401,INVALID_SERVICE_KEY", "LEGACY,BEARER,401,INVALID_SERVICE_KEY", "LEGACY,BOTH,401,UNAUTHORIZED",
            "TRANSITION,KEY,200,active", "TRANSITION,BEARER,200,active", "TRANSITION,NONE,401,INVALID_SERVICE_KEY",
            "TRANSITION,BOTH,401,UNAUTHORIZED", "TRANSITION,INVALID_BEARER_AND_KEY,401,UNAUTHORIZED",
            "WORKLOAD_ONLY,BEARER,200,active", "WORKLOAD_ONLY,KEY,401,UNAUTHORIZED",
            "WORKLOAD_ONLY,NONE,401,UNAUTHORIZED", "WORKLOAD_ONLY,BOTH,401,UNAUTHORIZED"})
    void introspectionAcceptsOnlyTheCredentialsOfItsMode(Mode mode, Credential credential, int expectedStatus, String code)
            throws Exception {
        var fixture = fixtures.get(mode);
        var request = introspect(fixture.validUserToken());
        switch (credential) {
            case KEY -> request.header(SERVICE_KEY_HEADER, SERVICE_KEY);
            case BAD_KEY -> request.header(SERVICE_KEY_HEADER, "invalid-test-key");
            case BEARER -> bearer(request, workloadToken(INTROSPECTION_CLIENT, INTROSPECT));
            case BOTH -> bearer(request, workloadToken(INTROSPECTION_CLIENT, INTROSPECT)).header(SERVICE_KEY_HEADER, SERVICE_KEY);
            case INVALID_BEARER_AND_KEY -> bearer(request, "invalid-fixture-token").header(SERVICE_KEY_HEADER, SERVICE_KEY);
            case NONE -> { }
        }
        var response = fixture.mvc().perform(request);
        if (expectedStatus == 200) {
            assertActive(response);
        } else {
            assertError(response, expectedStatus, code);
            verifyNoInteractions(fixture.users());
        }
    }

    @Test
    void preservesTheLegacyWrongKeyEnvelopeAndRejectsDuplicateCredentials() throws Exception {
        var legacy = fixtures.get(Mode.LEGACY);
        legacy.mvc().perform(introspect(legacy.validUserToken()).header(SERVICE_KEY_HEADER, "wrong-key"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string("{\"code\":\"INVALID_SERVICE_KEY\",\"message\":\"Invalid internal service credentials\"}"));
        assertError(legacy.mvc().perform(bearer(introspect(legacy.validUserToken()), legacy.validUserToken())),
                401, "INVALID_SERVICE_KEY");
        var transition = fixtures.get(Mode.TRANSITION);
        var userToken = transition.validUserToken();
        var bearer = "Bearer " + workloadToken(INTROSPECTION_CLIENT, INTROSPECT);
        assertError(transition.mvc().perform(introspect(userToken).header(SERVICE_KEY_HEADER, SERVICE_KEY, SERVICE_KEY)),
                401, "UNAUTHORIZED");
        assertError(transition.mvc().perform(introspect(userToken).header(HttpHeaders.AUTHORIZATION, bearer, bearer)),
                401, "UNAUTHORIZED");
        verifyNoInteractions(legacy.users(), transition.users());
    }

    @ParameterizedTest
    @ValueSource(strings = {"gateway-introspection", "billing-introspection", "payment-introspection", "property-introspection",
            "rental-introspection", "notification-introspection"})
    void permitsEachVerifiedIntrospectionClient(String client) throws Exception {
        var fixture = fixtures.get(Mode.WORKLOAD_ONLY);
        assertActive(fixture.mvc().perform(bearer(introspect(fixture.validUserToken()), workloadToken(client, INTROSPECT))));
    }

    @ParameterizedTest
    @CsvSource({"billing-owner-lookup,auth.tokens.introspect", "billing-introspection,auth.owner.read"})
    void introspectionRequiresBothIdentityAndScope(String client, String scope) throws Exception {
        var fixture = fixtures.get(Mode.TRANSITION);
        assertError(fixture.mvc().perform(bearer(introspect(fixture.validUserToken()), workloadToken(client, scope))), 403, "ACCESS_DENIED");
        verifyNoInteractions(fixture.users());
    }

    @ParameterizedTest(name = "Rejects {0}")
    @MethodSource("invalidWorkloadClaims")
    void rejectsInvalidWorkloadClaimsOnBothEndpoints(String description, Consumer<JWTClaimsSet.Builder> change) throws Exception {
        assertRejectedWorkload(OWNER_CLIENT, OWNER_READ, get(OWNER), change);
        var bodyToken = fixtures.get(Mode.WORKLOAD_ONLY).validUserToken();
        assertRejectedWorkload(INTROSPECTION_CLIENT, INTROSPECT, introspect(bodyToken), change);
    }

    static Stream<Arguments> invalidWorkloadClaims() {
        return Stream.of(
                badClaim("wrong issuer", claims -> claims.issuer("https://different.test.invalid")),
                badClaim("wrong audience", claims -> claims.audience("billing-service")),
                badClaim("multiple audiences", claims -> claims.audience(List.of("auth-service", "billing-service"))),
                badClaim("expired token", claims -> claims.expirationTime(Date.from(Instant.now().minusSeconds(45)))),
                badClaim("future iat", claims -> claims.issueTime(Date.from(Instant.now().plusSeconds(90)))),
                badClaim("future nbf", claims -> claims.notBeforeTime(Date.from(Instant.now().plusSeconds(90)))),
                badClaim("missing iat", claims -> claims.issueTime(null)),
                badClaim("missing exp", claims -> claims.expirationTime(null)),
                badClaim("excessive lifetime", claims -> claims.expirationTime(Date.from(Instant.now().plusSeconds(7200)))),
                badClaim("missing jti", claims -> claims.jwtID(null)),
                badClaim("missing scope", claims -> claims.claim("scope", null)),
                badClaim("wildcard scope", claims -> claims.claim("scope", "auth.*")),
                badClaim("missing sub", claims -> claims.subject(null)),
                badClaim("different client and subject", claims -> claims.claim("client_id", "another-client")),
                badClaim("user role", claims -> claims.claim("role", "OWNER")),
                badClaim("user role list", claims -> claims.claim("roles", List.of("ROLE_OWNER"))));
    }

    @ParameterizedTest
    @EnumSource(InvalidSignature.class)
    void rejectsWrongTypeAlgorithmAndKeyOnBothEndpoints(InvalidSignature invalid) throws Exception {
        var fixture = fixtures.get(Mode.TRANSITION);
        assertError(fixture.mvc().perform(bearer(get(OWNER), invalidToken(invalid, OWNER_CLIENT, OWNER_READ))), 401, "UNAUTHORIZED");
        assertError(fixture.mvc().perform(bearer(introspect(fixture.validUserToken()),
                invalidToken(invalid, INTROSPECTION_CLIENT, INTROSPECT))), 401, "UNAUTHORIZED");
        verifyNoInteractions(fixture.users());
    }

    @ParameterizedTest
    @EnumSource(InactiveUserToken.class)
    void introspectionKeepsTheExistingUserTokenSemantics(InactiveUserToken state) throws Exception {
        var fixture = fixtures.get(Mode.WORKLOAD_ONLY);
        var user = account(USER_ID, Role.CUSTOMER, UserStatus.ACTIVE);
        String userToken = fixture.validUserToken();
        switch (state) {
            case EXPIRED -> userToken = fixture.userToken(Instant.now().minusSeconds(90));
            case REVOKED -> user.invalidateTokens();
            case LOCKED -> user.setStatus(UserStatus.LOCKED);
            case ROLE_CHANGED -> user.setRole(Role.STAFF);
            case WORKLOAD -> userToken = workloadToken(INTROSPECTION_CLIENT, INTROSPECT);
        }
        when(fixture.users().findById(USER_ID)).thenReturn(Optional.of(user));

        fixture.mvc().perform(bearer(introspect(userToken), workloadToken(INTROSPECTION_CLIENT, INTROSPECT)))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"active\":false,\"userId\":null,\"username\":null,\"role\":null,\"expiresAt\":null}",
                        JsonCompareMode.STRICT));
    }

    @Test
    void preservesUserProfileAuthenticationAndInternalDenyByDefault() throws Exception {
        var fixture = fixtures.get(Mode.WORKLOAD_ONLY);
        String workload = workloadToken(OWNER_CLIENT, OWNER_READ);
        fixture.mvc().perform(bearer(get("/api/users/me"), fixture.validUserToken()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(USER_ID.toString()));
        fixture.mvc().perform(bearer(get("/api/users/me"), workload)).andExpect(status().isUnauthorized());
        assertError(fixture.mvc().perform(bearer(post(OWNER), workload)), 403, "ACCESS_DENIED");
        assertError(fixture.mvc().perform(bearer(get("/internal/auth/unused"), workload)), 403, "ACCESS_DENIED");
    }

    @Test
    void validatesTheExistingRequestBodyAfterAuthenticatingTheWorkloadCaller() throws Exception {
        var fixture = fixtures.get(Mode.WORKLOAD_ONLY);
        var request = post(INTROSPECTION).contentType(MediaType.APPLICATION_JSON).content("{\"token\":\" \"}");
        assertError(fixture.mvc().perform(bearer(request, workloadToken(INTROSPECTION_CLIENT, INTROSPECT))), 400, "VALIDATION_ERROR");
        verifyNoInteractions(fixture.users());
    }

    private void assertRejectedWorkload(String client, String scope, MockHttpServletRequestBuilder request,
                                        Consumer<JWTClaimsSet.Builder> change) throws Exception {
        var fixture = fixtures.get(Mode.WORKLOAD_ONLY);
        var claims = claims(client, scope);
        change.accept(claims);
        String token = sign(activeKey, JWSAlgorithm.RS256, "at+jwt", activeKey.getKeyID(), claims);
        assertError(fixture.mvc().perform(bearer(request, token)), 401, "UNAUTHORIZED");
        verifyNoInteractions(fixture.users());
    }

    private String invalidToken(InvalidSignature invalid, String client, String scope) throws JOSEException {
        var claims = claims(client, scope);
        String kid = activeKey.getKeyID();
        return switch (invalid) {
            case WRONG_SIGNATURE -> sign(oldKey, JWSAlgorithm.RS256, "at+jwt", kid, claims);
            case UNKNOWN_KID -> sign(activeKey, JWSAlgorithm.RS256, "at+jwt", "unregistered-key", claims);
            case MISSING_KID -> sign(activeKey, JWSAlgorithm.RS256, "at+jwt", null, claims);
            case WRONG_TYPE -> sign(activeKey, JWSAlgorithm.RS256, "JWT", kid, claims);
            case MISSING_TYPE -> sign(activeKey, JWSAlgorithm.RS256, null, kid, claims);
            case WRONG_ALGORITHM -> sign(activeKey, JWSAlgorithm.RS512, "at+jwt", kid, claims);
        };
    }

    private String workloadToken(String client, String scope) throws JOSEException {
        return sign(activeKey, JWSAlgorithm.RS256, "at+jwt", activeKey.getKeyID(), claims(client, scope));
    }

    private static String sign(RSAKey key, JWSAlgorithm algorithm, String type, String kid, JWTClaimsSet.Builder claims)
            throws JOSEException {
        var header = new JWSHeader.Builder(algorithm).keyID(kid);
        if (type != null) {
            header.type(new JOSEObjectType(type));
        }
        var jwt = new SignedJWT(header.build(), claims.build());
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    private static JWTClaimsSet.Builder claims(String client, String scope) {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder().issuer(ISSUER).audience("auth-service").subject(client)
                .claim("client_id", client).claim("scope", scope).jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(now.minusSeconds(90))).expirationTime(Date.from(now.plusSeconds(210)));
    }

    private static Arguments badClaim(String name, Consumer<JWTClaimsSet.Builder> replace) {
        return Arguments.of(name, replace);
    }

    private static MockHttpServletRequestBuilder introspect(String userToken) {
        return post(INTROSPECTION).contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("token", userToken)));
    }

    private static MockHttpServletRequestBuilder bearer(MockHttpServletRequestBuilder request, String token) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    private static void assertError(ResultActions response, int code, String error) throws Exception {
        response.andExpect(status().is(code)).andExpect(jsonPath("$.code").value(error));
        if (code == 401 && "UNAUTHORIZED".equals(error)) {
            response.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"));
        }
    }

    private static void assertActive(ResultActions response) throws Exception {
        response.andExpect(status().isOk()).andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.userId").value(USER_ID.toString())).andExpect(jsonPath("$.username").value("fixture-user"))
                .andExpect(jsonPath("$.role").value("CUSTOMER")).andExpect(jsonPath("$.expiresAt").exists());
    }

    private static AppUser account(UUID id, Role role, UserStatus state) {
        var account = new AppUser("fixture-user", "fixture-hash", "Sample User", "fixture@test.invalid", null, role);
        ReflectionTestUtils.setField(account, "id", id);
        account.setStatus(state);
        return account;
    }

    private static Fixture startContext(Mode mode, WorkloadSigningKeys keys) {
        var context = new GenericWebApplicationContext();
        context.setServletContext(new MockServletContext());
        var properties = new LinkedHashMap<String, Object>(Map.of(
                "app.jwt.issuer", USER_ISSUER, "app.jwt.secret", "fixture-only-user-secret-abcdefghijklmnopqrstuvwxyz"));
        if (mode != Mode.LEGACY) {
            properties.put("app.internal.introspection-mode", mode.name());
        }
        if (mode != Mode.WORKLOAD_ONLY) {
            properties.put("app.internal.service-key", SERVICE_KEY);
        }
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("internal auth fixture", properties));
        var users = mock(UserRepository.class);
        var profiles = mock(UserManagementService.class);
        when(profiles.me(USER_ID)).thenReturn(UserResponse.from(account(USER_ID, Role.CUSTOMER, UserStatus.ACTIVE)));
        context.registerBean(UserRepository.class, () -> users);
        context.registerBean(UserManagementService.class, () -> profiles);
        // This isolated security fixture deliberately has no database or promotion service.
        // Keep promotion disabled here; its actual wiring is exercised in the HTTP/MySQL integration test.
        var promotions = mock(TenantRolePromotionService.class);
        when(promotions.enabled()).thenReturn(false);
        context.registerBean(TenantRolePromotionService.class, () -> promotions);
        context.registerBean(WorkloadProperties.class, () -> new WorkloadProperties(ISSUER, 300, null, Map.of()));
        if (keys != null) {
            context.registerBean(WorkloadSigningKeys.class, () -> keys);
        }
        new AnnotatedBeanDefinitionReader(context).register(WebFixture.class);
        context.refresh();
        var mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(context.getBean(FilterChainProxy.class)).build();
        return new Fixture(context, mvc, users);
    }

    private record Fixture(GenericWebApplicationContext context, MockMvc mvc, UserRepository users) implements AutoCloseable {
        String validUserToken() {
            return userToken(Instant.now().plusSeconds(300));
        }

        String userToken(Instant expiration) {
            var claims = JwtClaimsSet.builder().issuer(USER_ISSUER).subject(USER_ID.toString())
                    .issuedAt(Instant.now().minusSeconds(180)).expiresAt(expiration)
                    .claim("username", "fixture-user").claim("roles", List.of("ROLE_CUSTOMER")).claim("tv", 0).build();
            return context.getBean(JwtEncoder.class)
                    .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
        }

        @Override
        public void close() {
            context.close();
        }
    }

    private enum Credential { NONE, KEY, BAD_KEY, BEARER, BOTH, INVALID_BEARER_AND_KEY }
    private enum InactiveUserToken { EXPIRED, REVOKED, LOCKED, ROLE_CHANGED, WORKLOAD }
    private enum InvalidSignature { WRONG_SIGNATURE, UNKNOWN_KID, MISSING_KID, WRONG_TYPE, MISSING_TYPE, WRONG_ALGORITHM }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, InternalWorkloadSecurityConfig.class, InternalAuthController.class, UsersController.class,
            OwnerLookupService.class, TokenIntrospectionService.class, ApiExceptionHandler.class})
    static class WebFixture {
    }
}
