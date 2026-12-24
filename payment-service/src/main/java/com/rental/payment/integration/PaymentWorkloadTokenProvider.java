package com.rental.payment.integration;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/** Acquires and caches Auth workload tokens per client, audience and scope. */
@Component
public final class PaymentWorkloadTokenProvider {
    public static final String AUDIENCE = "billing-service";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration RENEW_BEFORE = Duration.ofSeconds(30);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public enum Client {
        CHECKOUT("payment-checkout", "WORKLOAD_PAYMENT_CHECKOUT_CLIENT_SECRET",
                "billing.reservations.reserve billing.reservations.read billing.reservations.prepare"),
        RECONCILIATION("payment-reconciliation", "WORKLOAD_PAYMENT_RECONCILIATION_CLIENT_SECRET",
                "billing.reservations.read billing.reservations.release"),
        OUTBOX("payment-outbox", "WORKLOAD_PAYMENT_OUTBOX_CLIENT_SECRET",
                "billing.ledger.apply billing.ledger.ack.read"),
        INTROSPECTION("payment-introspection", "WORKLOAD_PAYMENT_INTROSPECTION_CLIENT_SECRET",
                "auth.tokens.introspect");

        private final String clientId;
        private final String secretEnvironmentVariable;
        private final String scope;

        Client(String clientId, String secretEnvironmentVariable, String scope) {
            this.clientId = clientId;
            this.secretEnvironmentVariable = secretEnvironmentVariable;
            this.scope = scope;
        }

        public String clientId() { return clientId; }
        public String scope() { return scope; }
        public String audience() { return this == INTROSPECTION ? "auth-service" : AUDIENCE; }
        String secretEnvironmentVariable() { return secretEnvironmentVariable; }
    }

    public record AccessToken(String value, Instant expiresAt) {}

    private record CacheKey(Client client, String audience, String scope) {}
    private record CachedToken(String value, Instant expiresAt) {
        boolean reusableAt(Instant now) {
            return expiresAt.isAfter(now.plus(RENEW_BEFORE));
        }
    }

    private final URI tokenUri;
    private final Map<Client, String> secrets;
    private final HttpClient http;
    private final Clock clock;
    private final ConcurrentHashMap<CacheKey, CachedToken> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<CacheKey, CompletableFuture<CachedToken>> renewals = new ConcurrentHashMap<>();

    @Autowired
    public PaymentWorkloadTokenProvider(
            @Value("${WORKLOAD_PAYMENT_TOKEN_URL:}") String tokenUrl,
            @Value("${WORKLOAD_PAYMENT_CHECKOUT_CLIENT_SECRET:}") String checkoutSecret,
            @Value("${WORKLOAD_PAYMENT_RECONCILIATION_CLIENT_SECRET:}") String reconciliationSecret,
            @Value("${WORKLOAD_PAYMENT_OUTBOX_CLIENT_SECRET:}") String outboxSecret,
            @Value("${WORKLOAD_PAYMENT_INTROSPECTION_CLIENT_SECRET:}") String introspectionSecret) {
        this(tokenUrl, Map.of(Client.CHECKOUT, checkoutSecret,
                Client.RECONCILIATION, reconciliationSecret, Client.OUTBOX, outboxSecret,
                Client.INTROSPECTION, introspectionSecret),
                HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NEVER).build(), Clock.systemUTC());
    }

    PaymentWorkloadTokenProvider(String tokenUrl, Map<Client, String> secrets, HttpClient http, Clock clock) {
        this.tokenUri = tokenUrl == null || tokenUrl.isBlank() ? null : validateWorkloadEndpoint(tokenUrl);
        this.secrets = Map.copyOf(secrets);
        this.http = http;
        this.clock = clock;
    }

    public void requireIntrospectionConfiguration() {
        requireCredential(Client.INTROSPECTION);
    }

    private String requireCredential(Client client) {
        String secret = secrets.get(client);
        if (secret == null || secret.isBlank()) throw new MissingCredential(client.secretEnvironmentVariable());
        if (tokenUri == null) throw new MissingCredential("WORKLOAD_PAYMENT_TOKEN_URL");
        return secret;
    }

    public AccessToken token(Client client) {
        if (client == null) throw new IllegalArgumentException("Workload client is required");
        CacheKey key = new CacheKey(client, client.audience(), client.scope());
        Instant now = clock.instant();
        CachedToken cached = cache.get(key);
        if (cached != null && cached.reusableAt(now)) return accessToken(cached);
        if (cached != null) cache.remove(key, cached);

        CompletableFuture<CachedToken> ownFlight = new CompletableFuture<>();
        CompletableFuture<CachedToken> flight = renewals.putIfAbsent(key, ownFlight);
        if (flight == null) {
            try {
                CachedToken acquired = requestToken(client);
                if (acquired.reusableAt(clock.instant())) cache.put(key, acquired);
                ownFlight.complete(acquired);
                return accessToken(acquired);
            } catch (RuntimeException ex) {
                ownFlight.completeExceptionally(ex);
                throw ex;
            } finally {
                renewals.remove(key, ownFlight);
            }
        }
        try {
            return accessToken(flight.join());
        } catch (CompletionException ex) {
            if (ex.getCause() instanceof RuntimeException cause) throw cause;
            throw new TemporarilyUnavailable();
        }
    }

    /** Removes only the matching cached token, so a late 401 cannot evict a newer token. */
    public void invalidate(Client client, String rejectedToken) {
        if (client == null || rejectedToken == null || rejectedToken.isBlank()) return;
        CacheKey key = new CacheKey(client, client.audience(), client.scope());
        cache.computeIfPresent(key, (ignored, cached) -> cached.value().equals(rejectedToken) ? null : cached);
    }

    private CachedToken requestToken(Client client) {
        String secret = requireCredential(client);
        String basic = formEncode(client.clientId()) + ":" + formEncode(secret);
        String authorization = "Basic " + Base64.getEncoder().encodeToString(basic.getBytes(StandardCharsets.UTF_8));
        String form = "grant_type=client_credentials&scope=" + formEncode(client.scope())
                + "&audience=" + formEncode(client.audience());
        HttpRequest request = HttpRequest.newBuilder(tokenUri).timeout(REQUEST_TIMEOUT)
                .header("Authorization", authorization)
                .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8)).build();

        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new TemporarilyUnavailable(ex);
        } catch (IOException ex) {
            throw new TemporarilyUnavailable(ex);
        }

        if (response.statusCode() == 401) throw new InvalidClient();
        if (response.statusCode() == 400) {
            String oauthError = oauthError(response.body());
            if ("invalid_scope".equals(oauthError)) throw new InvalidScope();
            if ("invalid_client".equals(oauthError)) throw new InvalidClient();
            throw new RejectedRequest();
        }
        if (response.statusCode() == 408 || response.statusCode() == 429
                || response.statusCode() == 503 || response.statusCode() >= 500) {
            throw new TemporarilyUnavailable();
        }
        if (response.statusCode() != 200) throw new RejectedRequest();

        try {
            var body = JSON.readTree(response.body());
            String accessToken = body.path("access_token").asString("");
            String tokenType = body.path("token_type").asString("");
            long expiresIn = body.path("expires_in").asLong(0);
            String grantedScope = body.path("scope").asString("");
            if (accessToken.isBlank() || !"Bearer".equalsIgnoreCase(tokenType)
                    || expiresIn < 1 || expiresIn > 3600
                    || !sameScopes(grantedScope, client.scope())) throw new InvalidResponse();
            return new CachedToken(accessToken, clock.instant().plusSeconds(expiresIn));
        } catch (RuntimeException ex) {
            if (ex instanceof WorkloadAuthenticationException) throw ex;
            throw new InvalidResponse();
        }
    }

    private static boolean sameScopes(String actual, String expected) {
        return java.util.Set.of(actual.trim().split("\\s+")).equals(java.util.Set.of(expected.split(" ")));
    }

    private static String oauthError(String body) {
        try {
            return JSON.readTree(body).path("error").asString("");
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private static String formEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public static URI validateWorkloadEndpoint(String value) {
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            boolean loopbackHttp = "http".equalsIgnoreCase(scheme)
                    && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host));
            if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !("https".equalsIgnoreCase(scheme) || loopbackHttp)) throw new IllegalArgumentException();
            return uri;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid workload endpoint configuration");
        }
    }

    private static AccessToken accessToken(CachedToken token) { return new AccessToken(token.value(), token.expiresAt()); }

    public abstract static class WorkloadAuthenticationException extends RuntimeException {
        WorkloadAuthenticationException(String message) { super(message); }
        WorkloadAuthenticationException(String message, Throwable cause) { super(message, cause); }
    }
    public static final class MissingCredential extends WorkloadAuthenticationException {
        MissingCredential(String variable) { super("Missing workload credential configuration: " + variable); }
    }
    public static final class InvalidClient extends WorkloadAuthenticationException {
        InvalidClient() { super("Auth rejected workload client credentials"); }
    }
    public static final class InvalidScope extends WorkloadAuthenticationException {
        InvalidScope() { super("Auth rejected the configured workload scope"); }
    }
    public static final class TemporarilyUnavailable extends WorkloadAuthenticationException {
        TemporarilyUnavailable() { super("Workload token service is temporarily unavailable"); }
        TemporarilyUnavailable(Throwable cause) { super("Workload token service is temporarily unavailable", cause); }
    }
    public static final class RejectedRequest extends WorkloadAuthenticationException {
        RejectedRequest() { super("Auth rejected the workload token request"); }
    }
    public static final class InvalidResponse extends WorkloadAuthenticationException {
        InvalidResponse() { super("Auth returned an invalid workload token response"); }
    }
}
