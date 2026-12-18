package com.rental.rental.property;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@Component
@ConditionalOnProperty(prefix = "app.workload", name = "enabled", havingValue = "true")
public class HttpInternalPropertyRoomLookup implements InternalPropertyRoomLookup {
    private final RestClient property;
    private final WorkloadTokenClient tokens;

    public HttpInternalPropertyRoomLookup(
            @Value("${app.property.base-url}") String baseUrl,
            WorkloadTokenClient tokens) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("Property URL is required");
        }
        SimpleClientHttpRequestFactory requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(3000);
        requests.setReadTimeout(5000);
        this.property = RestClient.builder().baseUrl(baseUrl).requestFactory(requests).build();
        this.tokens = tokens;
    }

    @Override
    public List<UUID> getRoomIds(UUID propertyId) {
        if (propertyId == null) {
            throw new IllegalArgumentException("propertyId is required");
        }
        try {
            UUID[] roomIds = property.get()
                    .uri("/internal/properties/{propertyId}/room-ids", propertyId)
                    .headers(h -> h.setBearerAuth(tokens.getAccessToken()))
                    .retrieve().body(UUID[].class);
            if (roomIds == null || Arrays.stream(roomIds).anyMatch(x -> x == null)) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Invalid Property response");
            }
            return Arrays.stream(roomIds).distinct().toList();
        } catch (HttpClientErrorException.NotFound ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Property not found", ex);
        } catch (RestClientException ex) {
            // Never treat outages, malformed responses or rejected workload tokens as an empty property.
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Property room lookup unavailable", ex);
        }
    }
}
