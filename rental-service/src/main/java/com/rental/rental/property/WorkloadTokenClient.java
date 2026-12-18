package com.rental.rental.property;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;

@Component
@ConditionalOnProperty(prefix = "app.workload", name = "enabled", havingValue = "true")
public class WorkloadTokenClient {
    private final RestClient http;
    private final String clientId;
    private final String clientSecret;
    private final String tokenUrl;
    private final Clock clock = Clock.systemUTC();

    private String cachedToken;
    private Instant refreshAt = Instant.EPOCH;

    public WorkloadTokenClient(
            @Value("${app.workload.token-uri}") String tokenUrl,
            @Value("${app.workload.client-id}") String clientId,
            @Value("${app.workload.client-secret}") String clientSecret) {
        if (tokenUrl.isBlank() || clientId.isBlank() || clientSecret.isBlank()) {
            throw new IllegalStateException("Workload token URL and client credentials are required");
        }
        this.tokenUrl = tokenUrl;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        SimpleClientHttpRequestFactory requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(3000);
        requests.setReadTimeout(5000);
        this.http = RestClient.builder().requestFactory(requests).build();
    }

    public synchronized String getAccessToken() {
        Instant now = clock.instant();
        if (cachedToken != null && now.isBefore(refreshAt)) {
            return cachedToken;
        }
        try {
            TokenResponse token = http.post()
                    .uri(tokenUrl)
                    .headers(h -> h.setBasicAuth(clientId, clientSecret, StandardCharsets.UTF_8))
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body("grant_type=client_credentials&scope=property.rooms.read")
                    .retrieve().body(TokenResponse.class);
            if (token == null || token.accessToken() == null || token.accessToken().isBlank()
                    || !"Bearer".equalsIgnoreCase(token.tokenType())
                    || token.expiresIn() == null || token.expiresIn() <= 0) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Invalid workload token response");
            }
            cachedToken = token.accessToken();
            refreshAt = now.plusSeconds(Math.max(0, token.expiresIn() - 30));
            return cachedToken;
        } catch (RestClientException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Workload token service unavailable", ex);
        }
    }

    record TokenResponse(
            @JsonProperty("access_token") String accessToken,
            @JsonProperty("token_type") String tokenType,
            @JsonProperty("expires_in") Long expiresIn) {}
}
