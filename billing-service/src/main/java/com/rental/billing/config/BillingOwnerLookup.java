package com.rental.billing.config;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
public class BillingOwnerLookup {
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CLIENT = "billing-owner-lookup";

    public enum Status { FOUND, NOT_FOUND, CONFLICT, UNAVAILABLE }

    public record Result(Status status, UUID ownerUserId) {}

    private final String baseUrl;
    private final String secret;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public BillingOwnerLookup(@Value("${auth.base-url}") String baseUrl,
            @Value("${WORKLOAD_BILLING_OWNER_LOOKUP_CLIENT_SECRET:}") String secret) {
        this.baseUrl = baseUrl;
        this.secret = secret;
    }

    public Result lookup() {
        if (secret.isBlank()) return result(Status.UNAVAILABLE);
        try {
            URI auth = URI.create(baseUrl);
            if (auth.getHost() == null || auth.getUserInfo() != null || auth.getQuery() != null
                    || auth.getFragment() != null || (!"http".equals(auth.getScheme())
                    && !"https".equals(auth.getScheme()))) return result(Status.UNAVAILABLE);

            String credentials = CLIENT + ":" + URLEncoder.encode(secret, StandardCharsets.UTF_8);
            var token = send(HttpRequest.newBuilder(auth.resolve("/oauth2/token")).timeout(TIMEOUT)
                    .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                            credentials.getBytes(StandardCharsets.UTF_8)))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "grant_type=client_credentials&audience=auth-service&scope=auth.owner.read"))
                    .build());
            if (token.statusCode() != 200) return result(Status.UNAVAILABLE);
            JsonNode body = JSON.readTree(token.body());
            String bearer = body.path("access_token").asText("");
            if (!"Bearer".equalsIgnoreCase(body.path("token_type").asText()) || bearer.isBlank()) {
                return result(Status.UNAVAILABLE);
            }
            var owner = send(HttpRequest.newBuilder(auth.resolve("/internal/auth/owner")).timeout(TIMEOUT)
                    .header("Authorization", "Bearer " + bearer).GET().build());
            return switch (owner.statusCode()) {
                case 200 -> {
                    String value = JSON.readTree(owner.body()).path("ownerUserId").asText("");
                    UUID id = UUID.fromString(value);
                    yield id.toString().equalsIgnoreCase(value) ? new Result(Status.FOUND, id)
                            : result(Status.UNAVAILABLE);
                }
                case 404 -> result(Status.NOT_FOUND);
                case 409 -> result(Status.CONFLICT);
                default -> result(Status.UNAVAILABLE);
            };
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return result(Status.UNAVAILABLE);
        } catch (IOException | RuntimeException ex) {
            return result(Status.UNAVAILABLE);
        }
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static Result result(Status status) {
        return new Result(status, null);
    }
}
