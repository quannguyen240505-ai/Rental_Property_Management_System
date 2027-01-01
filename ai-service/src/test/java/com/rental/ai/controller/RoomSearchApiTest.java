package com.rental.ai.controller;

import com.rental.ai.exception.AiException;
import com.rental.ai.integration.RoomEmbeddingClient;
import com.rental.ai.integration.RoomSnapshotClient;
import com.rental.ai.repository.RoomVectorStore;
import com.rental.ai.util.RoomJson;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eureka.client.enabled=false", "app.auth.internal-service-key=room-test-only-key-01234567890123456789",
        "app.ai.gemini.model=fixture", "app.ai.gemini.api-key=", "app.ai.rooms.sync-enabled=false"
})
class RoomSearchApiTest {
    private static final String CLIENT = "property-ai-room-search";
    private static final String SCOPE = "ai.rooms.search";
    private static final String AUDIENCE = "ai-service";
    private static final String A = "11111111-1111-4111-8111-111111111111";
    private static final String B = "22222222-2222-4222-8222-222222222222";
    private static final String BELOW = "44444444-4444-4444-8444-444444444444";
    private static final String FOREIGN = "33333333-3333-4333-8333-333333333333";
    private static final HttpClient CLIENT_HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static RSAKey key;
    private static HttpServer keys;
    private static String issuer;
    @LocalServerPort private int port;
    @MockitoBean private RoomEmbeddingClient embeddings;
    @MockitoBean private RoomVectorStore store;
    @MockitoBean private RoomSnapshotClient snapshots;

    @DynamicPropertySource
    static void setupKeys(DynamicPropertyRegistry props) throws Exception {
        key = new RSAKeyGenerator(2048).keyID("room-tests-key").generate();
        keys = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + keys.getAddress().getPort();
        keys.createContext("/oauth2/jwks", exchange -> {
            byte[] body = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        keys.start();
        props.add("app.ai.rooms.workload.issuer", () -> issuer);
        props.add("app.ai.rooms.workload.jwks-url", () -> issuer + "/oauth2/jwks");
    }

    @AfterAll
    static void cleanup() {
        keys.stop(0);
        CLIENT_HTTP.close();
    }

    @BeforeEach void defaultModel() {
        when(embeddings.modelVersion()).thenReturn("model-v1");
    }

    @Test
    void rejectsMissingLegacyUserExpiredSignatureAndWrongAudienceAndIssuer() throws Exception {
        String body = payload(List.of(), 1);
        assertThat(post(RoomSearchController.SEARCH, null, body).statusCode()).isEqualTo(401);
        assertThat(post(RoomSearchController.SEARCH, "user-fixture", body).statusCode()).isEqualTo(401);
        assertThat(post(RoomSearchController.SEARCH, jwt(issuer, "property-service", CLIENT, SCOPE, key, false), body)
                .statusCode()).isEqualTo(401);
        assertThat(post(RoomSearchController.SEARCH, jwt(issuer + "/different", AUDIENCE, CLIENT, SCOPE, key, false), body)
                .statusCode()).isEqualTo(401);
        assertThat(post(RoomSearchController.SEARCH, jwt(issuer, AUDIENCE, CLIENT, SCOPE, key, true), body)
                .statusCode()).isEqualTo(401);
        RSAKey unrelated = new RSAKeyGenerator(2048).keyID(key.getKeyID()).generate();
        assertThat(post(RoomSearchController.SEARCH, jwt(issuer, AUDIENCE, CLIENT, SCOPE, unrelated, false), body)
                .statusCode()).isEqualTo(401);
        verifyNoInteractions(store, snapshots);
    }

    @Test
    void requiresClientIdentityAndExactScopeOnBothRoutes() throws Exception {
        for (String route : List.of(RoomSearchController.SEARCH, RoomSearchController.RERANK)) {
            assertThat(post(route, jwt(issuer, AUDIENCE, "ai-property-room-sync", SCOPE, key, false), "{}")
                    .statusCode()).isEqualTo(403);
            assertThat(post(route, jwt(issuer, AUDIENCE, CLIENT, "auth.tokens.introspect", key, false), "{}")
                    .statusCode()).isEqualTo(403);
        }
        assertThat(post(RoomSearchController.RERANK, valid(), "{}").statusCode()).isEqualTo(501);
        verifyNoInteractions(store, snapshots);
    }

    @Test
    void filtersEligibleIdsAndBreaksTiesByRoomId() throws Exception {
        when(store.candidates(List.of(B, A, BELOW), "model-v1")).thenReturn(List.of(
                new RoomVectorStore.Candidate(FOREIGN, vector(1)),
                new RoomVectorStore.Candidate(B, vector(0.81)),
                new RoomVectorStore.Candidate(A, vector(0.81)),
                new RoomVectorStore.Candidate(BELOW, vector(0.80))));
        when(embeddings.query("phòng có gác")).thenReturn(vector(1));
        var result = post(RoomSearchController.SEARCH, valid(), payload(List.of(B, A, BELOW), 3));
        assertThat(result.statusCode()).isEqualTo(200);
        var json = RoomJson.MAPPER.readTree(result.body());
        assertThat(json.path("matches").get(0).path("roomId").asString()).isEqualTo(A);
        assertThat(json.path("matches").get(0).path("score").doubleValue()).isCloseTo(0.905, org.assertj.core.api.Assertions.within(1e-12));
        assertThat(json.path("matches").get(1).path("roomId").asString()).isEqualTo(B);
        assertThat(result.body()).doesNotContain(FOREIGN, BELOW, "embedding");
        verifyNoInteractions(snapshots);
    }

    @Test
    void emptyListNeverLooksUpVectorsAndThousandIdsFitTheInternalBodyLimit() throws Exception {
        var empty = post(RoomSearchController.SEARCH, valid(), payload(List.of(), 1));
        assertThat(empty.statusCode()).isEqualTo(200);
        assertThat(empty.body()).isEqualTo("{\"matches\":[]}");
        verifyNoInteractions(store, embeddings);
        var ids = IntStream.range(0, 1000).mapToObj(i -> new UUID(0, i).toString()).toList();
        when(store.candidates(ids, "model-v1")).thenReturn(List.of());
        assertThat(post(RoomSearchController.SEARCH, valid(), payload(ids, 50)).statusCode()).isEqualTo(200);
        verify(store).candidates(ids, "model-v1");
        verify(embeddings, never()).query(anyString());
        var tooMany = new ArrayList<>(ids);
        tooMany.add(A);
        assertThat(post(RoomSearchController.SEARCH, valid(), payload(tooMany, 50)).statusCode()).isEqualTo(400);
    }

    @Test
    void validatesDuplicatesMalformedAndOutages() throws Exception {
        for (String body : List.of(payload(List.of(A, A.toUpperCase()), 1), payload(List.of("1-2-3-4-5"), 1),
                payload(List.of(A), 0), payload(List.of(A), 51), "{\"query\":12,\"eligibleRoomIds\":[],\"topK\":1}",
                "{\"query\":\"x\",\"eligibleRoomIds\":[],\"topK\":\"1\"}", payload(List.of(), 1) + "{}")) {
            assertThat(post(RoomSearchController.SEARCH, valid(), body).statusCode()).isEqualTo(400);
        }
        assertThat(post(RoomSearchController.SEARCH, valid(), "x".repeat(66000)).statusCode()).isEqualTo(413);
        when(store.candidates(List.of(A), "model-v1")).thenThrow(RoomVectorStore.unavailable());
        assertThat(post(RoomSearchController.SEARCH, valid(), payload(List.of(A), 1)).statusCode()).isEqualTo(503);
        doReturn(List.of(new RoomVectorStore.Candidate(A, vector(1)))).when(store).candidates(List.of(A), "model-v1");
        when(embeddings.query("phòng có gác")).thenThrow(new AiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                "ROOM_EMBEDDING_UNAVAILABLE", "Embedding không khả dụng"));
        assertThat(post(RoomSearchController.SEARCH, valid(), payload(List.of(A), 1)).statusCode()).isEqualTo(503);
    }

    private static String valid() throws Exception { return jwt(issuer, AUDIENCE, CLIENT, SCOPE, key, false); }

    private static String jwt(String issuerValue, String audience, String client, String scope, RSAKey signer, boolean expired)
            throws Exception {
        Instant now = Instant.now();
        var claims = new JWTClaimsSet.Builder().issuer(issuerValue).audience(audience).subject(client)
                .claim("client_id", client).claim("scope", scope).jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(expired ? now.minusSeconds(600) : now))
                .expirationTime(Date.from(expired ? now.minusSeconds(90) : now.plusSeconds(300))).build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signer.getKeyID())
                .type(new JOSEObjectType("at+jwt")).build(), claims);
        jwt.sign(new RSASSASigner(signer));
        return jwt.serialize();
    }

    private HttpResponse<String> post(String path, String token, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10))
                .header("X-Service-Key", "room-test-only-key-01234567890123456789").header("Content-Type", "application/json");
        if (token != null) request.header("Authorization", "Bearer " + token);
        return CLIENT_HTTP.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String payload(List<String> ids, int topK) {
        return RoomJson.MAPPER.writeValueAsString(Map.of("query", "phòng có gác", "eligibleRoomIds", ids, "topK", topK));
    }

    private static List<Double> vector(double first) {
        var values = new ArrayList<>(Collections.nCopies(384, 0.0));
        values.set(0, first);
        values.set(1, Math.sqrt(1 - first * first));
        return values;
    }
}
