package com.rental.billing.service;

import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

@Component
public class MeterPropertyVerifier {
    private final RestTemplate http;
    private final String baseUrl;

    public MeterPropertyVerifier(@Value("${property.base-url:http://localhost:8082}") String baseUrl) {
        this.baseUrl = baseUrl;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(5000);
        http = new RestTemplate(factory);
    }

    public record Property(UUID id) {}
    public record Room(UUID id, UUID propertyId) {}

    public java.util.List<String> assignedProperties() {
        Property[] properties = get("/api/properties", Property[].class, bearerRequest());
        if (properties == null || java.util.Arrays.stream(properties)
                .anyMatch(property -> property == null || property.id() == null)) {
            throw unavailable();
        }
        return java.util.Arrays.stream(properties).map(property -> property.id().toString()).distinct().toList();
    }

    public String propertyForRoom(String roomId) {
        UUID roomKey = UUID.fromString(roomId);
        Room room = get("/api/rooms/" + roomKey, Room.class, bearerRequest());
        if (room == null || !roomKey.equals(room.id()) || room.propertyId() == null) {
            throw unavailable();
        }
        return room.propertyId().toString();
    }

    public void requireProperty(String propertyId) {
        requireProperty(UUID.fromString(propertyId), bearerRequest());
    }

    private HttpEntity<Void> bearerRequest() {
        var attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes servlet)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "BEARER_REQUIRED");
        }
        String bearer = servlet.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
        if (bearer == null || !bearer.startsWith("Bearer ") || bearer.substring(7).isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "BEARER_REQUIRED");
        }
        var headers = new HttpHeaders();
        headers.set(HttpHeaders.AUTHORIZATION, bearer);
        return new HttpEntity<>(headers);
    }

    public void verify(String roomId, String propertyId) {
        UUID propertyKey = UUID.fromString(propertyId);
        String actualProperty = propertyForRoom(roomId);
        requireProperty(propertyKey, bearerRequest());
        if (!propertyKey.toString().equals(actualProperty)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ROOM_PROPERTY_MISMATCH");
        }
    }

    private void requireProperty(UUID propertyKey, HttpEntity<Void> request) {
        Property property = get("/api/properties/" + propertyKey, Property.class, request);
        if (property == null || !propertyKey.equals(property.id())) {
            throw unavailable();
        }
    }

    private <T> T get(String path, Class<T> type, HttpEntity<Void> request) {
        try {
            return http.exchange(baseUrl + path, HttpMethod.GET, request, type).getBody();
        } catch (HttpClientErrorException ex) {
            int status = ex.getStatusCode().value();
            if (status == 401 || status == 403 || status == 404) {
                throw new ResponseStatusException(ex.getStatusCode(), "PROPERTY_CONTEXT_REJECTED", ex);
            }
            throw unavailable();
        } catch (RestClientException ex) {
            throw unavailable();
        }
    }

    private ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PROPERTY_CONTEXT_UNAVAILABLE");
    }
}
