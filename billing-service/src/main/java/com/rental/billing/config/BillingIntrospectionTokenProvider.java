package com.rental.billing.config;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import org.springframework.security.oauth2.server.resource.introspection.OAuth2IntrospectionException;
import tools.jackson.databind.json.JsonMapper;

final class BillingIntrospectionTokenProvider {
    private static final String CLIENT = "billing-introspection";
    private static final String SCOPE = "auth.tokens.introspect";
    private static final String AUDIENCE = "auth-service";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http;
    private final URI tokenUri;
    private final String authorization;
    private AccessToken cached;
    private record AccessToken(String value, Instant expiresAt) {}

    BillingIntrospectionTokenProvider(URI auth, String secret, HttpClient http) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("WORKLOAD_BILLING_INTROSPECTION_CLIENT_SECRET is required in TRANSITION");
        }
        this.http = http;
        this.tokenUri = auth.resolve("/oauth2/token");
        String credentials = CLIENT + ":" + URLEncoder.encode(secret, StandardCharsets.UTF_8);
        this.authorization = "Basic " + Base64.getEncoder().encodeToString(
                credentials.getBytes(StandardCharsets.UTF_8));
    }

    synchronized String token() {
        if (cached != null && cached.expiresAt().isAfter(Instant.now().plusSeconds(30))) return cached.value();
        cached = null;
        var request = HttpRequest.newBuilder(tokenUri).timeout(Duration.ofSeconds(5))
                .header("Authorization", authorization)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials&audience="
                        + AUDIENCE + "&scope=" + SCOPE)).build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) throw unavailable();
            var body = JSON.readTree(response.body());
            String token = body.path("access_token").asString("");
            long expiresIn = body.path("expires_in").asLong(0);
            if (token.isBlank() || !"Bearer".equalsIgnoreCase(body.path("token_type").asString(""))
                    || !SCOPE.equals(body.path("scope").asString("")) || expiresIn < 1 || expiresIn > 3600) {
                throw unavailable();
            }
            cached = new AccessToken(token, Instant.now().plusSeconds(expiresIn));
            return token;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException | RuntimeException ex) {
            throw unavailable();
        }
    }

    synchronized void invalidate(String rejected) {
        if (cached != null && cached.value().equals(rejected)) cached = null;
    }

    static URI validateAuthEndpoint(String baseUrl) {
        URI uri = URI.create(baseUrl);
        String host = uri.getHost();
        boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
        if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !("https".equalsIgnoreCase(uri.getScheme()) || (loopback && "http".equalsIgnoreCase(uri.getScheme())))) {
            throw new IllegalArgumentException("Invalid Auth workload endpoint configuration");
        }
        return uri;
    }

    private static OAuth2IntrospectionException unavailable() {
        return new OAuth2IntrospectionException("Auth workload token unavailable");
    }
}
