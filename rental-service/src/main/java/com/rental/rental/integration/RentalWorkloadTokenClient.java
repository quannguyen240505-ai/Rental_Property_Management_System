package com.rental.rental.integration;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
@Component
public class RentalWorkloadTokenClient {
    private final RentalWorkloadHttpClient http;
    private final String authBaseUrl;
    private final Map<TokenKey, CachedToken> cache =
            new HashMap<>();
    public RentalWorkloadTokenClient(
            RentalWorkloadHttpClient http,
            @Value("${rental.outbound.auth-base-url:}")
                    String authBaseUrl) {
        this.http = http;
        this.authBaseUrl = authBaseUrl;
    }
    public synchronized String token(
            String clientId,
            String clientSecret,
            String audience,
            String scope) {
        if (authBaseUrl.isBlank()
                || clientId == null
                || clientId.isBlank()
                || clientSecret == null
                || clientSecret.isBlank()
                || audience == null
                || audience.isBlank()
                || scope == null
                || scope.isBlank()) {
            throw new FinanceEvidenceUnavailableException(
                    "Workload credentials are not configured");
        }
        TokenKey key = new TokenKey(
                clientId, audience, scope);
        Instant now = Instant.now();
        CachedToken cached = cache.get(key);
        if (cached != null
                && cached.usableUntil().isAfter(now)) {
            return cached.value();
        }
        cache.remove(key);
        URI endpoint =
                RentalWorkloadHttpClient
                        .checkedBaseUrl(authBaseUrl)
                        .resolve("/oauth2/token");
        String credentials =
                encode(clientId)
                + ":"
                + encode(clientSecret);
        String basic = Base64.getEncoder()
                .encodeToString(credentials.getBytes(
                        StandardCharsets.UTF_8));
        String form =
                "grant_type=client_credentials"
                + "&audience=" + encode(audience)
                + "&scope=" + encode(scope);
        var request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json")
                .header(
                        "Content-Type",
                        "application/x-www-form-urlencoded")
                .header(
                        "Authorization",
                        "Basic " + basic)
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
        Map<?, ?> response = http.exchange(
                request,
                Map.class);
        Object accessToken = response.get("access_token");
        Object tokenType = response.get("token_type");
        Object expiresIn = response.get("expires_in");
        Object grantedScope = response.get("scope");
        if (!(accessToken instanceof String value)
                || value.isBlank()
                || value.length() > 16384
                || !(tokenType instanceof String type)
                || !"Bearer".equalsIgnoreCase(type)
                || !(expiresIn instanceof Number ttl)
                || ttl.longValue() <= 30
                || ttl.longValue() > 3600
                || !(grantedScope instanceof String granted)
                || !scope.equals(granted)) {
            throw new FinanceEvidenceUnavailableException(
                    "Invalid workload token response");
        }
        Instant usableUntil =
                now.plusSeconds(ttl.longValue() - 30);
        cache.put(
                key,
                new CachedToken(value, usableUntil));
        return value;
    }
    public <T> T withToken(
            String clientId,
            String clientSecret,
            String audience,
            String scope,
            java.util.function.Function<String, T> action) {
        String first = token(
                clientId,
                clientSecret,
                audience,
                scope);
        try {
            return action.apply(first);
        } catch (
                RentalWorkloadHttpClient
                        .UnauthorizedUpstreamException ex) {
            invalidate(
                    clientId,
                    audience,
                    scope,
                    first);
            String refreshed = token(
                    clientId,
                    clientSecret,
                    audience,
                    scope);
            try {
                return action.apply(refreshed);
            } catch (
                    RentalWorkloadHttpClient
                            .UnauthorizedUpstreamException retryFailure) {
                invalidate(
                        clientId,
                        audience,
                        scope,
                        refreshed);
                throw new FinanceEvidenceUnavailableException(
                        "Upstream rejected refreshed workload token");
            }
        }
    }
    private synchronized void invalidate(
            String clientId,
            String audience,
            String scope,
            String rejectedToken) {
        var key = new TokenKey(
                clientId,
                audience,
                scope);
        var cached = cache.get(key);
        if (cached != null
                && cached.value().equals(rejectedToken)) {
            cache.remove(key);
        }
    }
    private static String encode(String value) {
        return URLEncoder.encode(
                value,
                StandardCharsets.UTF_8);
    }
    private record TokenKey(
            String clientId,
            String audience,
            String scope
    ) {}
    private record CachedToken(
            String value,
            Instant usableUntil
    ) {
        @Override
        public String toString() {
            return "CachedToken[redacted]";
        }
    }
}
