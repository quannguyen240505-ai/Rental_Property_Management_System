package com.rental.gateway;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = {ApiGatewayApplication.class, GatewayWorkloadPolicyTest.RouteFixture.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"eureka.client.enabled=false", "app.auth.internal-service-key=" + GatewayWorkloadPolicyTest.SERVICE_KEY,
                "app.cors.frontend-origin=" + GatewayWorkloadPolicyTest.ORIGIN, "server.address=127.0.0.1"})
class GatewayWorkloadPolicyTest {
    static final String SERVICE_KEY = "test-only-gateway-service-key-0123456789abcdef";
    static final String ORIGIN = "http://localhost:4200";
    private static final String USER_TOKEN = "fixture-user-token";
    private static final List<String> INTERNAL_HEADERS = List.of("X-Service-Key", "X-User-Id", "X-User-Role", "X-Username");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static final AtomicInteger INTROSPECTIONS = new AtomicInteger();
    private static final AtomicInteger FORWARDED = new AtomicInteger();
    private static final AtomicInteger AUTH_STATUS = new AtomicInteger(200);
    private static final AtomicReference<String> INTROSPECTION_KEY = new AtomicReference<>();
    private static final AtomicReference<List<String>> RECEIVED_INTERNAL_HEADERS = new AtomicReference<>();
    private static final AtomicReference<String> RECEIVED_BEARER = new AtomicReference<>();
    private static HttpServer upstream;

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void configureUpstreams(DynamicPropertyRegistry properties) throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/internal/auth/introspect", exchange -> {
            INTROSPECTIONS.incrementAndGet();
            INTROSPECTION_KEY.set(exchange.getRequestHeaders().getFirst("X-Service-Key"));
            String token = JSON.readTree(exchange.getRequestBody().readAllBytes()).get("token").asString();
            boolean active = USER_TOKEN.equals(token) && SERVICE_KEY.equals(INTROSPECTION_KEY.get());
            String response = active ? JSON.writeValueAsString(Map.of("active", true, "userId", UUID.randomUUID(),
                    "role", "OWNER", "expiresAt", Instant.now().plusSeconds(300).toString())) : "{\"active\":false}";
            reply(exchange, AUTH_STATUS.get(), response);
        });
        upstream.createContext("/", exchange -> {
            FORWARDED.incrementAndGet();
            RECEIVED_INTERNAL_HEADERS.set(INTERNAL_HEADERS.stream().filter(exchange.getRequestHeaders()::containsKey).toList());
            RECEIVED_BEARER.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String query = exchange.getRequestURI().getRawQuery();
            reply(exchange, 200, JSON.writeValueAsString(Map.of("path", exchange.getRequestURI().getPath(),
                    "query", query == null ? "" : query)));
        });
        upstream.start();
        properties.add("app.auth.base-url", GatewayWorkloadPolicyTest::baseUrl);
        properties.add("spring.cloud.discovery.client.simple.instances[AUTH-SERVICE][0].uri", GatewayWorkloadPolicyTest::baseUrl);
        properties.add("spring.cloud.discovery.client.simple.instances[PROPERTY-SERVICE][0].uri", GatewayWorkloadPolicyTest::baseUrl);
        properties.add("spring.cloud.discovery.client.simple.instances[AI-SERVICE][0].uri", GatewayWorkloadPolicyTest::baseUrl);
    }

    @AfterAll
    static void closeClients() {
        if (upstream != null) {
            upstream.stop(0);
        }
        HTTP.close();
    }

    @ParameterizedTest
    @CsvSource({"GET,/internal", "GET,/internal/payment-reservations/fixture", "GET,/internal/rooms/search-snapshot",
            "GET,/internal/room-holds/11111111-1111-4111-8111-111111111111/deposit-approval", "POST,/oauth2/token",
            "GET,/oauth2/jwks", "OPTIONS,/oauth2/token", "GET,/OAUTH2/JWKS/"})
    void blocksInternalPathsBeforeUserAuthenticationOrCors(String method, String path) throws Exception {
        int authCalls = INTROSPECTIONS.get();
        int forwarded = FORWARDED.get();
        var result = send(request(path).method(method, HttpRequest.BodyPublishers.noBody())
                .header("Authorization", "Bearer " + USER_TOKEN).header("Origin", ORIGIN)
                .header("Access-Control-Request-Method", "POST"));
        assertThat(result.statusCode()).isEqualTo(403);
        assertThat(FORWARDED.get()).isEqualTo(forwarded);
        assertThat(INTROSPECTIONS.get()).isEqualTo(authCalls);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/%69nternal", "/oauth2/%74oken", "/oauth2/jwks/", "/internal//fixture",
            "/oauth2/./jwks", "/oauth2/jwks;param=value", "/oauth2%2Fjwks", "/%2569nternal"})
    void rejectsAmbiguousAndEncodedInternalPaths(String path) throws Exception {
        int forwarded = FORWARDED.get();
        int authCalls = INTROSPECTIONS.get();
        assertThat(send(request(path).GET()).statusCode()).isIn(400, 403);
        assertThat(FORWARDED.get()).isEqualTo(forwarded);
        assertThat(INTROSPECTIONS.get()).isEqualTo(authCalls);
    }

    @Test
    void rejectsRewrittenDownstreamInternalPath() throws Exception {
        int forwarded = FORWARDED.get();
        assertThat(send(request("/api/public/rooms/workload-rewrite-fixture").GET()).statusCode()).isEqualTo(403);
        assertThat(FORWARDED.get()).isEqualTo(forwarded);
    }

    @Test
    void stripsSpoofedInternalHeadersAndPreservesUserBearerForwarding() throws Exception {
        var request = request("/api/users/me").GET().header("Authorization", "Bearer " + USER_TOKEN);
        INTERNAL_HEADERS.forEach(header -> request.header(header.toLowerCase(Locale.ROOT), "untrusted-fixture"));
        var result = send(request);
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(result.body()).get("path").asString()).isEqualTo("/api/users/me");
        assertThat(RECEIVED_INTERNAL_HEADERS.get()).isEmpty();
        assertThat(RECEIVED_BEARER.get()).isEqualTo("Bearer " + USER_TOKEN);
        assertThat(INTROSPECTION_KEY.get()).isEqualTo(SERVICE_KEY);
    }

    @Test
    void aiChatRequiresAnActiveUserBearerAndStripsSpoofedHeaders() throws Exception {
        int forwarded = FORWARDED.get();
        assertThat(send(aiChat().header("X-User-Role", "OWNER")).statusCode()).isEqualTo(401);
        assertThat(send(aiChat().header("Authorization", "Bearer inactive-fixture")).statusCode()).isEqualTo(401);
        assertThat(FORWARDED.get()).isEqualTo(forwarded);

        var request = aiChat().header("Authorization", "Bearer " + USER_TOKEN);
        INTERNAL_HEADERS.forEach(header -> request.header(header, "untrusted-fixture"));
        var result = send(request);
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(result.body()).get("path").asString()).isEqualTo("/api/ai/chat");
        assertThat(RECEIVED_INTERNAL_HEADERS.get()).isEmpty();
        assertThat(RECEIVED_BEARER.get()).isEqualTo("Bearer " + USER_TOKEN);
        assertThat(FORWARDED.get()).isEqualTo(forwarded + 1);
    }

    @Test
    void aiRouteOnlyAcceptsPostAndRejectsLargeBodies() throws Exception {
        int forwarded = FORWARDED.get();
        var get = request("/api/ai/chat").GET().header("Authorization", "Bearer " + USER_TOKEN);
        assertThat(send(get).statusCode()).isEqualTo(404);

        var large = request("/api/ai/chat").header("Authorization", "Bearer " + USER_TOKEN)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"question\":\"" + "x".repeat(17_000) + "\"}"));
        assertThat(send(large).statusCode()).isEqualTo(413);
        assertThat(FORWARDED.get()).isEqualTo(forwarded);
    }

    @Test
    void forwardsAiDocumentDownloadsOnlyForAuthenticatedGet() throws Exception {
        String path = "/api/ai/documents?name=pricing-and-fees.md";
        int forwarded = FORWARDED.get();
        assertThat(send(request(path).GET()).statusCode()).isEqualTo(401);
        assertThat(send(request(path).header("Authorization", "Bearer " + USER_TOKEN)
                .POST(HttpRequest.BodyPublishers.noBody())).statusCode()).isEqualTo(404);
        assertThat(FORWARDED.get()).isEqualTo(forwarded);

        var result = send(request(path).GET().header("Authorization", "Bearer " + USER_TOKEN));
        assertThat(result.statusCode()).isEqualTo(200);
        var body = JSON.readTree(result.body());
        assertThat(body.get("path").asString()).isEqualTo("/api/ai/documents");
        assertThat(body.get("query").asString()).isEqualTo("name=pricing-and-fees.md");
        assertThat(RECEIVED_BEARER.get()).isEqualTo("Bearer " + USER_TOKEN);
        assertThat(FORWARDED.get()).isEqualTo(forwarded + 1);
    }

    @Test
    void preservesPublicLoginRoomsAndCorsPreflight() throws Exception {
        int authCalls = INTROSPECTIONS.get();
        var login = send(request("/api/auth/login").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")));
        assertThat(login.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(login.body()).get("path").asString()).isEqualTo("/api/auth/login");
        var rooms = send(request("/api/public/rooms/example%2Droom").header("X-User-Role", "untrusted-fixture").GET());
        assertThat(rooms.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(rooms.body()).get("path").asString()).isEqualTo("/api/public/rooms/example-room");
        var search = send(request("/api/public/rooms/search?q=fixture").GET());
        assertThat(search.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(search.body()).get("path").asString()).isEqualTo("/api/public/rooms/search");
        assertThat(RECEIVED_INTERNAL_HEADERS.get()).isEmpty();
        var preflight = send(request("/api/auth/login").method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", ORIGIN).header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "Content-Type"));
        assertThat(preflight.statusCode()).isEqualTo(200);
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Origin")).contains(ORIGIN);
        assertThat(INTROSPECTIONS.get()).isEqualTo(authCalls);
    }

    @Test
    void rejectsWorkloadBearerOnPublicUserRoutes() throws Exception {
        var claims = new JWTClaimsSet.Builder().issuer("https://workload.test.invalid").audience("billing-service")
                .subject("payment-checkout").claim("client_id", "payment-checkout").claim("scope", "billing.reservations.read")
                .issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(300))).jwtID(UUID.randomUUID().toString())
                .build();
        var workloadToken = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).type(new JOSEObjectType("at+jwt"))
                .keyID("gateway-test-key").build(), claims);
        workloadToken.sign(new RSASSASigner(new RSAKeyGenerator(2048).generate()));
        int forwarded = FORWARDED.get();
        var protectedApi = send(request("/api/users/me").header("Authorization", "Bearer " + workloadToken.serialize()).GET());
        assertThat(protectedApi.statusCode()).isEqualTo(401);
        var publicApi = send(request("/api/public/rooms").header("Authorization", "Bearer " + workloadToken.serialize()).GET());
        assertThat(publicApi.statusCode()).isEqualTo(401);
        assertThat(FORWARDED.get()).isEqualTo(forwarded);
    }

    @Test
    void preservesMissingUserCredentialAndAuthOutageResponses() throws Exception {
        assertThat(send(request("/api/users/me").GET()).statusCode()).isEqualTo(401);
        int forwarded = FORWARDED.get();
        AUTH_STATUS.set(503);
        try {
            var result = send(request("/api/users/me").header("Authorization", "Bearer " + USER_TOKEN).GET());
            assertThat(result.statusCode()).isEqualTo(503);
            assertThat(FORWARDED.get()).isEqualTo(forwarded);
        } finally {
            AUTH_STATUS.set(200);
        }
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10));
    }

    private HttpRequest.Builder aiChat() {
        return request("/api/ai/chat").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"question\":\"Xem phòng thế nào?\"}"));
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String baseUrl() {
        return "http://127.0.0.1:" + upstream.getAddress().getPort();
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
    static class RouteFixture {
        @Bean
        RouteLocator rewriteFixture(RouteLocatorBuilder builder) {
            return builder.routes().route("workload-rewrite-fixture", route -> route.order(-10)
                    .path("/api/public/rooms/workload-rewrite-fixture").filters(filters -> filters.setPath("/oauth2/jwks"))
                    .uri(baseUrl())).build();
        }
    }
}
