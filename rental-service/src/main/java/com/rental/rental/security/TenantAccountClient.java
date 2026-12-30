package com.rental.rental.security;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.UUID;

@Component
public class TenantAccountClient {
    private final RestTemplate http;
    private final URI authUrl;

    @Autowired
    public TenantAccountClient(@Value("${app.auth.introspect-url}") URI introspectUrl) {
        this(new RestTemplate(requestFactory()), introspectUrl);
    }

    TenantAccountClient(RestTemplate http, URI authUrl) {
        this.http = http;
        this.authUrl = authUrl;
    }

    public void requireEligible(UUID userId, String authorization) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.AUTHORIZATION, authorization);
        Account account;
        try {
            URI endpoint = authUrl.resolve("/api/users/" + userId);
            var response = http.exchange(endpoint, HttpMethod.GET, new HttpEntity<>(headers), Account.class);
            account = response.getStatusCode().value() == 200 ? response.getBody() : null;
        } catch (HttpClientErrorException.NotFound ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Tenant account not found");
        } catch (HttpClientErrorException.Unauthorized ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Auth Service rejected authentication");
        } catch (HttpClientErrorException.Forbidden ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Tenant account lookup denied");
        } catch (RestClientException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Auth Service unavailable");
        }

        if (account == null || !userId.equals(account.id()) || account.role() == null || account.status() == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Invalid Auth Service account response");
        }
        if (!"ACTIVE".equals(account.status()) || !("CUSTOMER".equals(account.role()) || "TENANT".equals(account.role()))) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Tenant account must be an active customer or tenant");
        }
    }

    private static JdkClientHttpRequestFactory requestFactory() {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        return factory;
    }

    private record Account(UUID id, String role, String status) {}
}
