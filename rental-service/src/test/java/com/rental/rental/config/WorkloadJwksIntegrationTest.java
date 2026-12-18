package com.rental.rental.config;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
class WorkloadJwksIntegrationTest {
    private static final String ISSUER =
            "http://127.0.0.1:8081";
    private static final String AUDIENCE =
            "rental-service";
    private static final String CLIENT =
            "property-rental-lookup";
    private HttpServer server;
    private KeyPair trustedKey;
    private JwtDecoder decoder;
    @BeforeEach
    void setup() throws Exception {
        KeyPairGenerator generator =
                KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        trustedKey = generator.generateKeyPair();
        RSAKey publicJwk = new RSAKey.Builder(
                (RSAPublicKey) trustedKey.getPublic())
                .keyID("test-key")
                .build();
        String jwks = new JWKSet(publicJwk).toString();
        server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth2/jwks", exchange -> {
            byte[] body = jwks.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set(
                    "Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        String jwksUri = "http://127.0.0.1:"
                + server.getAddress().getPort()
                + "/oauth2/jwks";
        decoder = WorkloadJwtDecoder.create(
                ISSUER, AUDIENCE, jwksUri);
    }
    @AfterEach
    void cleanup() {
        if (server != null) {
            server.stop(0);
        }
    }
    private String signToken(
            KeyPair signingKey,
            String issuer,
            String audience,
            String clientId,
            String type,
            long expirySeconds) throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(audience)
                .subject(clientId)
                .claim("client_id", clientId)
                .claim("scope", "rental.tenants.read")
                .jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(now.minusSeconds(5)))
                .expirationTime(Date.from(
                        now.plusSeconds(expirySeconds)))
                .build();
        JWSHeader header = new JWSHeader.Builder(
                JWSAlgorithm.RS256)
                .type(new JOSEObjectType(type))
                .keyID("test-key")
                .build();
        SignedJWT jwt = new SignedJWT(header, claims);
        jwt.sign(new RSASSASigner(
                (RSAPrivateKey) signingKey.getPrivate()));
        return jwt.serialize();
    }
    private String token(
            String issuer,
            String audience,
            String clientId,
            String type,
            long expirySeconds) throws Exception {
        return signToken(
                trustedKey,
                issuer,
                audience,
                clientId,
                type,
                expirySeconds);
    }
    @Test
    void acceptsValidSignedWorkloadJwt() throws Exception {
        String jwt = token(
                ISSUER, AUDIENCE, CLIENT, "at+jwt", 240);
        assertEquals(CLIENT, decoder.decode(jwt).getSubject());
    }
    @Test
    void rejectsTokenSignedWithUntrustedPrivateKey()
            throws Exception {
        KeyPairGenerator generator =
                KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair attackerKey = generator.generateKeyPair();
        String jwt = signToken(
                attackerKey,
                ISSUER,
                AUDIENCE,
                CLIENT,
                "at+jwt",
                240);
        assertThrows(JwtException.class,
                () -> decoder.decode(jwt));
    }
    @Test
    void rejectsWrongIssuer() throws Exception {
        String jwt = token(
                "http://wrong-issuer",
                AUDIENCE, CLIENT, "at+jwt", 240);
        assertThrows(JwtException.class,
                () -> decoder.decode(jwt));
    }
    @Test
    void rejectsWrongAudience() throws Exception {
        String jwt = token(
                ISSUER,
                "property-service",
                CLIENT,
                "at+jwt",
                240);
        assertThrows(JwtException.class,
                () -> decoder.decode(jwt));
    }
    @Test
    void callerAuthorizationIsSeparatedFromJwtValidation()
            throws Exception {
        String jwt = token(
                ISSUER,
                AUDIENCE,
                "unknown-service",
                "at+jwt",
                240);
        // The shared decoder validates token authenticity.
        // Endpoint authorization rejects unauthorized callers.
        assertEquals(
                "unknown-service",
                decoder.decode(jwt).getSubject());
    }
    @Test
    void rejectsWrongTokenType() throws Exception {
        String jwt = token(
                ISSUER, AUDIENCE, CLIENT, "JWT", 240);
        assertThrows(JwtException.class,
                () -> decoder.decode(jwt));
    }
    @Test
    void rejectsExpiredToken() throws Exception {
        String jwt = token(
                ISSUER, AUDIENCE, CLIENT, "at+jwt", -120);
        assertThrows(JwtException.class,
                () -> decoder.decode(jwt));
    }
    @Test
    void rejectsTokenWithExcessiveLifetime()
            throws Exception {
        String jwt = token(
                ISSUER, AUDIENCE, CLIENT, "at+jwt", 7200);
        assertThrows(JwtException.class,
                () -> decoder.decode(jwt));
    }
}
