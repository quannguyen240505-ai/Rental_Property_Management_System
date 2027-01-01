
package com.rental.auth.workload;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Key;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import com.rental.auth.config.SecurityConfig;
import com.rental.auth.controller.InternalAuthController;
import com.rental.auth.controller.InternalCustomerNamesController;
import com.rental.auth.dto.response.CustomerDisplayName;
import com.rental.auth.enums.Role;
import com.rental.auth.entity.AppUser;
import com.rental.auth.enums.Role;
import com.rental.auth.enums.UserStatus;
import com.rental.auth.exception.ApiExceptionHandler;
import com.rental.auth.repository.UserRepository;
import com.rental.auth.service.OwnerLookupService;
import com.rental.auth.service.TokenIntrospectionService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(
        classes = WorkloadOAuthEndpointTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "eureka.client.enabled=false",
                "server.address=127.0.0.1",
                "app.workload.enabled=true",
                "app.workload.issuer=http://localhost:8081",
                "app.workload.signing.active-kid=current-test-key",
                "app.jwt.secret=test-only-user-jwt-secret-abcdefghijklmnopqrstuvwxyz",
                "app.internal.service-key=" + WorkloadOAuthEndpointTest.INTROSPECTION_KEY
        }
)
class WorkloadOAuthEndpointTest {

    static final String INTROSPECTION_KEY =
            "test-only-introspection-key-abcdefghijklmnopqrstuvwxyz";

    private static final String ISSUER = "http://localhost:8081";
    private static final String AUDIENCE = "billing-service";
    private static final String CURRENT = "current-test-key";
    private static final String NEXT = "next-test-key";
    private static final String READ = "billing.reservations.read";
    private static final String GRANT = "grant_type=client_credentials";

    private static final Map<String, String> SECRETS = Stream.of(
            "auth-rental-role-verifier",
            "payment-checkout",
            "payment-reconciliation",
            "payment-outbox",
            "property-rental-lookup",
            "rental-property-lookup",
            "property-owner-lookup",
            "property-ai-room-search",
            "ai-property-room-sync",
            "property-customer-names",
            "billing-owner-lookup",
            "gateway-introspection",
            "billing-introspection",
            "payment-introspection",
            "property-introspection",
            "rental-introspection",
            "notification-introspection",
            "rental-property-lifecycle",
            "rental-property-pricing")
            .collect(Collectors.toUnmodifiableMap(
                    id -> id,
                    id -> "test:credential+" + UUID.randomUUID()));

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @TempDir
    static Path keyDirectory;

    @LocalServerPort
    int port;

    @Autowired
    WorkloadOAuthController controller;

    @Autowired
    UserRepository users;

    @DynamicPropertySource
    static void workloadConfiguration(DynamicPropertyRegistry props)
            throws Exception {

        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);

        writeKeyPair(CURRENT, generator.generateKeyPair());
        writeKeyPair(NEXT, generator.generateKeyPair());

        props.add(
                "app.workload.signing.private-key-path",
                () -> keyPath(CURRENT, "private").toString());

        props.add(
                "app.workload.signing.public-key-path",
                () -> keyPath(CURRENT, "public").toString());

        props.add(
                "app.workload.signing.rotation-public-keys",
                () -> NEXT + "=" + keyPath(NEXT, "public"));

        var encoder = new BCryptPasswordEncoder(12);

        SECRETS.forEach((id, secret) -> {
            String envPrefix = "auth-rental-role-verifier".equals(id)
                    ? "WORKLOAD_AUTH_RENTAL_ROLE_VERIFIER"
                    : "WORKLOAD_AUTH_" + id.toUpperCase(Locale.ROOT).replace('-', '_');

            String hash = encoder.encode(secret);

            if ("property-customer-names".equals(id)) {
                String root = "app.workload.clients." + id;
                props.add(root + ".enabled", () -> true);
                props.add(root + ".secret-hash", () -> hash);
                props.add(root + ".audience", () -> "auth-service");
                props.add(root + ".scopes[0]", () -> "auth.customer-names.read");
            }
            props.add(envPrefix + "_ENABLED", () -> true);
            props.add(envPrefix + "_SECRET_HASH", () -> hash);
        });
    }

    @AfterAll
    static void closeHttpClient() {
        HTTP.close();
    }

    @ParameterizedTest
    @CsvSource({
            "auth-rental-role-verifier, rental-service, rental.tenant-role.verify",
            "payment-checkout, billing-service, billing.reservations.reserve billing.reservations.read billing.reservations.prepare",
            "payment-reconciliation, billing-service, billing.reservations.read billing.reservations.release",
            "payment-outbox, billing-service, billing.ledger.apply billing.ledger.ack.read",
            "property-rental-lookup, rental-service, rental.tenants.read",
            "rental-property-lookup, property-service, property.rooms.read",
            "rental-property-lookup, property-service, property.occupancy-history.read",
            "property-owner-lookup, auth-service, auth.owner.read",
            "property-ai-room-search, ai-service, ai.rooms.search",
            "ai-property-room-sync, property-service, property.rooms.search-snapshot.read",
            "billing-owner-lookup, auth-service, auth.owner.read",
            "gateway-introspection, auth-service, auth.tokens.introspect",
            "billing-introspection, auth-service, auth.tokens.introspect",
            "payment-introspection, auth-service, auth.tokens.introspect",
            "property-introspection, auth-service, auth.tokens.introspect",
            "rental-introspection, auth-service, auth.tokens.introspect",
            "notification-introspection, auth-service, auth.tokens.introspect",
            "rental-property-lifecycle, property-service, property.rooms.write",
            "rental-property-pricing, property-service, property.pricing.read"
    })
    void issuesSignedClientCredentialsToken(
            String client, String audience, String scope) throws Exception {

        var response = token(
                "/oauth2/token",
                basic(client, SECRETS.get(client)),
                "application/x-www-form-urlencoded",
                GRANT + "&audience=" + audience + "&scope=" + encode(scope));

        assertThat(response.statusCode()).isEqualTo(200);
        assertNoStore(response);

        var result = JSON.readTree(response.body());

        assertThat(result.propertyNames()).containsExactlyInAnyOrder(
                "access_token", "token_type", "expires_in", "scope");

        assertThat(result.get("token_type").asString()).isEqualTo("Bearer");
        assertThat(result.get("expires_in").asInt()).isEqualTo(300);
        assertThat(result.get("scope").asString()).isEqualTo(scope);

        var jwt = SignedJWT.parse(result.get("access_token").asString());

        assertThat(jwt.getHeader().getType().toString()).isEqualTo("at+jwt");
        assertThat(jwt.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.RS256);
        assertThat(jwt.getHeader().getKeyID()).isEqualTo(CURRENT);

        assertThat(jwt.verify(
                new RSASSAVerifier(publicKey(jwks(), CURRENT)))).isTrue();

        var claims = jwt.getJWTClaimsSet();

        assertThat(claims.getIssuer()).isEqualTo(ISSUER);
        assertThat(claims.getAudience()).containsExactly(audience);
        assertThat(claims.getSubject()).isEqualTo(client);
        assertThat(claims.getStringClaim("client_id")).isEqualTo(client);
        assertThat(claims.getStringClaim("scope")).isEqualTo(scope);
        assertThat(claims.getJWTID()).isNotBlank();

        assertThat(claims.getClaims()).containsOnlyKeys(
                "iss", "aud", "sub", "client_id",
                "iat", "exp", "jti", "scope");

        assertThat(Duration.between(
                claims.getIssueTime().toInstant(),
                claims.getExpirationTime().toInstant()))
                .isEqualTo(Duration.ofSeconds(300));
    }

    @ParameterizedTest
    @MethodSource("invalidRequests")
    void returnsOAuthErrorWithoutCredentialOrToken(
            String url,
            String authorization,
            String contentType,
            String body,
            int status,
            String error) throws Exception {

        var response = token(url, authorization, contentType, body);

        assertThat(response.statusCode()).isEqualTo(status);
        assertNoStore(response);

        assertThat(JSON.readTree(response.body()).propertyNames())
                .containsExactly("error");

        assertThat(JSON.readTree(response.body()).get("error").asString())
                .isEqualTo(error);

        if (status == 401) {
            assertThat(response.headers().firstValue("WWW-Authenticate"))
                    .contains("Basic realm=\"workload\"");
        }
    }

    static Stream<Arguments> invalidRequests() {

        String url = "/oauth2/token";
        String form = "application/x-www-form-urlencoded";

        String good = basic(
                "payment-checkout",
                SECRETS.get("payment-checkout"));

        String body = GRANT + "&scope=" + READ;

        String withoutSeparator = Base64.getEncoder()
                .encodeToString(
                        "test-credential".getBytes(StandardCharsets.UTF_8));

        String ownerClient = "property-owner-lookup";
        String owner = basic(ownerClient, SECRETS.get(ownerClient));
        String ownerBody = GRANT + "&scope=auth.owner.read";

        return Stream.of(
                Arguments.of(url, null, form, body,
                        401, "invalid_client"),

                Arguments.of(url, "Basic", form, body,
                        401, "invalid_client"),

                Arguments.of(url, "Basic !!!", form, body,
                        401, "invalid_client"),

                Arguments.of(url, "Basic " + withoutSeparator, form, body,
                        401, "invalid_client"),

                Arguments.of(url, basic("", ""), form, body,
                        401, "invalid_client"),

                Arguments.of(url, good.replace("Basic ", "Basic  "), form, body,
                        401, "invalid_client"),

                Arguments.of(url, good.replace("Basic ", "Basic."), form, body,
                        401, "invalid_client"),

                Arguments.of(url,
                        basic("payment-checkout", "wrong-test-secret"),
                        form, body, 401, "invalid_client"),

                Arguments.of(url,
                        basic("unregistered-test-client", "test-secret"),
                        form, body, 401, "invalid_client"),

                Arguments.of(url, "Bearer synthetic-user-token", form, body,
                        401, "invalid_client"),

                Arguments.of(url, good, form,
                        "grant_type=refresh_token&scope=" + READ,
                        400, "unsupported_grant_type"),

                Arguments.of(url, good, form, "scope=" + READ,
                        400, "invalid_request"),

                Arguments.of(url, good, form, GRANT,
                        400, "invalid_scope"),

                Arguments.of(url, good, form,
                        GRANT + "&scope=billing.reservations.release",
                        400, "invalid_scope"),

                Arguments.of(url, good, form, body + "&scope=" + READ,
                        400, "invalid_request"),

                Arguments.of(url, good, form, GRANT + "&scope=%ZZ",
                        400, "invalid_request"),

                Arguments.of(url, good, "application/json", "{}",
                        400, "invalid_request"),

                Arguments.of(url, good, null, body,
                        400, "invalid_request"),

                Arguments.of(url + "?client_secret=placeholder",
                        good, form, body, 400, "invalid_request"),

                Arguments.of(url, good, form,
                        body + "&client_secret=placeholder",
                        400, "invalid_request"),

                Arguments.of(url, good, form,
                        body + "&audience=another-service",
                        400, "invalid_request"),

                Arguments.of(url,
                        basic(ownerClient, "incorrect-test-secret"),
                        form, ownerBody, 401, "invalid_client"),

                Arguments.of(url,
                        basic(ownerClient, SECRETS.get("billing-owner-lookup")),
                        form, ownerBody, 401, "invalid_client"),

                Arguments.of(url, owner, form,
                        GRANT + "&scope=auth.tokens.introspect",
                        400, "invalid_scope"),

                Arguments.of(url, owner, form,
                        ownerBody + "&audience=billing-service",
                        400, "invalid_request"),

                Arguments.of(url, owner, form,
                        ownerBody + "&audience=auth-service+billing-service",
                        400, "invalid_request")
        );
    }

    @Test
    void acceptsAnIssuedOwnerLookupTokenWithTheLocalKeySet()
            throws Exception {

        UUID ownerId = UUID.randomUUID();

        var owner = mock(AppUser.class);

        when(owner.getId()).thenReturn(ownerId);
        when(owner.getStatus()).thenReturn(UserStatus.ACTIVE);
        when(users.findAllByRole(Role.OWNER)).thenReturn(List.of(owner));

        String client = "billing-owner-lookup";

        var issued = token(
                "/oauth2/token",
                basic(client, SECRETS.get(client)),
                "application/x-www-form-urlencoded",
                GRANT + "&scope=auth.owner.read");

        assertThat(issued.statusCode()).isEqualTo(200);

        String accessToken = JSON.readTree(issued.body())
                .get("access_token").asString();

        var lookup = send(
                request("/internal/auth/owner")
                        .header("Authorization", "Bearer " + accessToken)
                        .GET());

        assertThat(lookup.statusCode()).isEqualTo(200);

        assertThat(JSON.readTree(lookup.body()).propertyNames())
                .containsExactly("ownerUserId");

        assertThat(JSON.readTree(lookup.body()).get("ownerUserId").asString())
                .isEqualTo(ownerId.toString());
    }

    @Test
    void rejectsCredentialsWhenTheConverterReturnsNoAuthentication() {

        var request = new MockHttpServletRequest("POST", "/oauth2/token") {
            @Override
            public String getHeader(String name) {
                return HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name)
                        ? null : super.getHeader(name);
            }
        };

        request.addHeader(
                HttpHeaders.AUTHORIZATION,
                basic("payment-checkout", SECRETS.get("payment-checkout")));

        request.setContentType(MediaType.APPLICATION_FORM_URLENCODED_VALUE);
        request.addParameter("grant_type", "client_credentials");
        request.addParameter("scope", READ);

        assertThatThrownBy(() -> controller.token(request))
                .isInstanceOfSatisfying(
                        OAuth2AuthenticationException.class,
                        error -> assertThat(error.getError().getErrorCode())
                                .isEqualTo("invalid_client"));
    }

    @Test
    void publishesOnlyPublicKeyParametersAndRetainsPreviousKeyDuringRotation()
            throws Exception {

        JWKSet published = jwks();

        assertThat(published.getKeys())
                .extracting(key -> key.getKeyID())
                .containsExactlyInAnyOrder(CURRENT, NEXT);

        for (var key : published.getKeys()) {
            assertThat(key.isPrivate()).isFalse();

            assertThat(key.toJSONObject())
                    .containsOnlyKeys("kty", "kid", "use", "alg", "n", "e");
        }

        var olderToken = requestCheckoutToken();

        var encoder = new BCryptPasswordEncoder(12);

        var client = new WorkloadProperties.Client(
                true,
                encoder.encode(SECRETS.get("payment-checkout")),
                AUDIENCE,
                Set.of(READ));

        var signing = new WorkloadProperties.Signing(
                NEXT,
                keyPath(NEXT, "private").toString(),
                keyPath(NEXT, "public").toString(),
                CURRENT + "=" + keyPath(CURRENT, "public"));

        var config = new WorkloadProperties(
                ISSUER,
                300,
                signing,
                Map.of("payment-checkout", client));

        var rotated = new WorkloadTokens(
                config,
                WorkloadSigningKeys.load(signing),
                Clock.systemUTC());

        var nextToken = SignedJWT.parse(
                (String) rotated.issue(
                        "payment-checkout",
                        SECRETS.get("payment-checkout"),
                        null,
                        READ)
                        .get("access_token"));

        var rotatedJwks = JWKSet.parse(rotated.jwks());

        assertThat(nextToken.getHeader().getKeyID()).isEqualTo(NEXT);

        assertThat(nextToken.verify(
                new RSASSAVerifier(publicKey(published, NEXT)))).isTrue();

        assertThat(olderToken.verify(
                new RSASSAVerifier(publicKey(rotatedJwks, CURRENT)))).isTrue();

        assertThat(nextToken.getJWTClaimsSet().getJWTID())
                .isNotEqualTo(olderToken.getJWTClaimsSet().getJWTID());

        var afterRotation = WorkloadSigningKeys.load(
                new WorkloadProperties.Signing(
                        NEXT,
                        keyPath(NEXT, "private").toString(),
                        keyPath(NEXT, "public").toString(),
                        ""));

        assertThat(afterRotation.publicKeys().getKeyByKeyId(CURRENT))
                .isNull();
    }

    @Test
    void rejectsMismatchedSigningPairAndDuplicateRotationKid() {

        var mismatched = new WorkloadProperties.Signing(
                CURRENT,
                keyPath(NEXT, "private").toString(),
                keyPath(CURRENT, "public").toString(),
                "");

        var duplicate = new WorkloadProperties.Signing(
                CURRENT,
                keyPath(CURRENT, "private").toString(),
                keyPath(CURRENT, "public").toString(),
                CURRENT + "=" + keyPath(NEXT, "public"));

        assertThatThrownBy(() -> WorkloadSigningKeys.load(mismatched))
                .isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> WorkloadSigningKeys.load(duplicate))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void workloadTokenCannotAuthenticateToUserApiOrIntrospection()
            throws Exception {

        String serviceToken = requestCheckoutToken().serialize();

        var user = send(
                request("/api/workload-test/user")
                        .header("Authorization", "Bearer " + serviceToken)
                        .GET());

        assertThat(user.statusCode()).isEqualTo(401);

        var introspection = send(
                request("/internal/auth/introspect")
                        .header("X-Service-Key", INTROSPECTION_KEY)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(
                                JSON.writeValueAsString(
                                        Map.of("token", serviceToken)))));

        assertThat(introspection.statusCode()).isEqualTo(200);

        assertThat(JSON.readTree(introspection.body())
                .get("active").asBoolean()).isFalse();
    }

    @Test
    void customerNameProjectionRequiresDedicatedWorkloadAndReturnsOnlyNames() throws Exception {
        UUID customer = UUID.randomUUID();
        when(users.findCustomerDisplayNames(Set.of(customer), Set.of(Role.CUSTOMER, Role.TENANT)))
                .thenReturn(List.of(new CustomerDisplayName(customer, "QA customer")));
        String body = JSON.writeValueAsString(Map.of("ids", List.of(customer)));
        String url = InternalCustomerNamesController.PATH;
        var noWorkload = send(request(url).header("X-Service-Key", INTROSPECTION_KEY)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)));
        assertThat(noWorkload.statusCode()).isEqualTo(401);

        var other = token("/oauth2/token", basic("property-introspection", SECRETS.get("property-introspection")),
                "application/x-www-form-urlencoded", GRANT + "&audience=auth-service&scope=auth.tokens.introspect");
        assertThat(other.statusCode()).isEqualTo(200);
        var forbidden = send(request(url).header("Authorization",
                        "Bearer " + JSON.readTree(other.body()).get("access_token").asString())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)));
        assertThat(forbidden.statusCode()).isEqualTo(403);

        var credential = token("/oauth2/token", basic("property-customer-names", SECRETS.get("property-customer-names")),
                "application/x-www-form-urlencoded", GRANT + "&audience=auth-service&scope=auth.customer-names.read");
        assertThat(credential.statusCode()).isEqualTo(200);
        String bearer = "Bearer " + JSON.readTree(credential.body()).get("access_token").asString();
        var allowed = send(request(url).header("Authorization", bearer)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)));
        assertThat(allowed.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(allowed.body())).isEqualTo(JSON.valueToTree(
                List.of(new CustomerDisplayName(customer, "QA customer"))));
        assertThat(allowed.headers().firstValue("Cache-Control")).isPresent().get().asString().contains("no-store");

        String largeRequest = JSON.writeValueAsString(Map.of("ids", java.util.Collections.nCopies(101, customer)));
        var invalid = send(request(url).header("Authorization", bearer)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(largeRequest)));
        assertThat(invalid.statusCode()).isEqualTo(400);
    }

    // Kiem tra cach ly quyen giua cac Property Workload Client.
    @ParameterizedTest
    @CsvSource({
            "rental-property-pricing, property.rooms.read",
            "rental-property-pricing, property.rooms.write",
            "rental-property-lookup, property.pricing.read",
            "rental-property-lifecycle, property.pricing.read",
            "rental-property-lifecycle, property.occupancy-history.read",
            "rental-property-pricing, property.occupancy-history.read",
            "rental-property-lookup, property.rooms.write"
    })
    void rejectsCrossClientPropertyScopes(
            String client, String scope) throws Exception {

        var response = token(
                "/oauth2/token",
                basic(client, SECRETS.get(client)),
                "application/x-www-form-urlencoded",
                GRANT + "&audience=property-service&scope=" + encode(scope));

        assertThat(response.statusCode()).isEqualTo(400);
        assertNoStore(response);

        var result = JSON.readTree(response.body());

        assertThat(result.propertyNames()).containsExactly("error");

        assertThat(result.get("error").asString())
                .isEqualTo("invalid_scope");
    }

    // Pricing Client khong duoc xin token cho service khac.
    @Test
    void rejectsPricingTokenForWrongAudience() throws Exception {

        String client = "rental-property-pricing";

        var response = token(
                "/oauth2/token",
                basic(client, SECRETS.get(client)),
                "application/x-www-form-urlencoded",
                GRANT + "&audience=billing-service"
                        + "&scope=property.pricing.read");

        assertThat(response.statusCode()).isEqualTo(400);
        assertNoStore(response);

        var result = JSON.readTree(response.body());

        assertThat(result.propertyNames()).containsExactly("error");

        assertThat(result.get("error").asString())
                .isEqualTo("invalid_request");
    }

    // Khong cho phep su dung secret cua Workload Client khac.
    @Test
    void rejectsPricingClientUsingAnotherClientSecret() throws Exception {

        var response = token(
                "/oauth2/token",
                basic(
                        "rental-property-pricing",
                        SECRETS.get("rental-property-lookup")),
                "application/x-www-form-urlencoded",
                GRANT + "&audience=property-service"
                        + "&scope=property.pricing.read");

        assertThat(response.statusCode()).isEqualTo(401);
        assertNoStore(response);

        var result = JSON.readTree(response.body());

        assertThat(result.propertyNames()).containsExactly("error");

        assertThat(result.get("error").asString())
                .isEqualTo("invalid_client");

        assertThat(response.headers().firstValue("WWW-Authenticate"))
                .contains("Basic realm=\"workload\"");
    }

    private JWKSet jwks() throws Exception {

        var response = send(request("/oauth2/jwks").GET());

        assertThat(response.statusCode()).isEqualTo(200);

        assertThat(response.headers().firstValue("Cache-Control"))
                .contains("max-age=300");

        return JWKSet.parse(response.body());
    }

    private SignedJWT requestCheckoutToken() throws Exception {

        var response = token(
                "/oauth2/token",
                basic("payment-checkout", SECRETS.get("payment-checkout")),
                "application/x-www-form-urlencoded",
                GRANT + "&scope=" + READ);

        assertThat(response.statusCode()).isEqualTo(200);

        return SignedJWT.parse(
                JSON.readTree(response.body())
                        .get("access_token").asString());
    }

    private HttpResponse<String> token(
            String path,
            String authorization,
            String contentType,
            String body) throws Exception {

        var request = request(path);

        if (authorization != null) {
            request.header("Authorization", authorization);
        }

        if (contentType != null) {
            request.header("Content-Type", contentType);
        }

        return send(request.POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    private HttpRequest.Builder request(String path) {

        return HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
    }

    private HttpResponse<String> send(HttpRequest.Builder request)
            throws IOException, InterruptedException {

        return HTTP.send(
                request.build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void assertNoStore(HttpResponse<String> response) {

        assertThat(response.headers().firstValue("Cache-Control"))
                .contains("no-store");

        assertThat(response.headers().firstValue("Pragma"))
                .contains("no-cache");
    }

    private static RSAKey publicKey(JWKSet keys, String kid) {
        return (RSAKey) keys.getKeyByKeyId(kid);
    }

    private static String basic(String id, String secret) {

        String text = encode(id) + ":" + encode(secret);

        return "Basic " + Base64.getEncoder()
                .encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static Path keyPath(String kid, String type) {
        return keyDirectory.resolve(kid + "-" + type + ".pem");
    }

    private static void writeKeyPair(String kid, KeyPair pair)
            throws IOException {

        writePem(
                keyPath(kid, "private"),
                "PRIVATE KEY",
                pair.getPrivate());

        writePem(
                keyPath(kid, "public"),
                "PUBLIC KEY",
                pair.getPublic());
    }

    private static void writePem(Path path, String type, Key key)
            throws IOException {

        var base64 = Base64.getMimeEncoder(64, new byte[]{'\n'});

        Files.writeString(
                path,
                "-----BEGIN " + type + "-----\n"
                        + base64.encodeToString(key.getEncoded())
                        + "\n-----END " + type + "-----\n");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = DataSourceAutoConfiguration.class)
    @Import({
            WorkloadAuthConfig.class,
            WorkloadOAuthController.class,
            InternalWorkloadSecurityConfig.class,
            SecurityConfig.class,
            InternalAuthController.class,
            InternalCustomerNamesController.class,
            TokenIntrospectionService.class,
            OwnerLookupService.class,
            ApiExceptionHandler.class,
            UserApiFixture.class
    })
    static class TestApplication {

        @Bean
        UserRepository userRepository() {
            return mock(UserRepository.class);
        }
    }

    @RestController
    static class UserApiFixture {

        @GetMapping("/api/workload-test/user")
        String user() {
            return "user fixture";
        }
    }
}
