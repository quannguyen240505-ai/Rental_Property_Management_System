package com.rental.rental.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

@Component
public class AuthIntrospectionClient {

    private final RestTemplate restTemplate = new RestTemplate(requestFactory());

    @Value("${app.auth.introspect-url}")
    private String introspectUrl;

    @Value("${app.auth.service-key}")
    private String serviceKey;

    public AuthUser introspect(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Service-Key", serviceKey);

        HttpEntity<Map<String, String>> request = new HttpEntity<>(
                Map.of("token", token),
                headers
        );

        try {
            ResponseEntity<AuthUser> response = restTemplate.exchange(
                    introspectUrl,
                    HttpMethod.POST,
                    request,
                    AuthUser.class
            );

            AuthUser user = response.getBody();
            if (response.getStatusCode().value() != 200 || user == null) {
                throw new AuthServiceUnavailableException();
            }
            return user;
        } catch (RestClientException ex) {
            throw new AuthServiceUnavailableException();
        }
    }

    private static JdkClientHttpRequestFactory requestFactory() {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        return factory;
    }

    public record AuthUser(
            boolean active,
            String userId,
            String username,
            String role,
            String expiresAt
    ) {}

    public static class AuthServiceUnavailableException
            extends RuntimeException {

        public AuthServiceUnavailableException() {
            super("Auth Service unavailable");
        }
    }
}
