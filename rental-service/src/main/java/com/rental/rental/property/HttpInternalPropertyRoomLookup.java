package com.rental.rental.property;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import com.rental.rental.integration.RentalWorkloadHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
@Component
@ConditionalOnProperty(
        prefix = "app.workload",
        name = "enabled",
        havingValue = "true")
public class HttpInternalPropertyRoomLookup
        implements InternalPropertyRoomLookup {
    private final RentalWorkloadHttpClient http;
    private final URI baseUrl;
    private final WorkloadTokenClient tokens;
    public HttpInternalPropertyRoomLookup(
            RentalWorkloadHttpClient http,
            @Value("${app.property.base-url}")
                    String baseUrl,
            WorkloadTokenClient tokens) {
        this.http = http;
        this.baseUrl =
                RentalWorkloadHttpClient.checkedBaseUrl(
                        baseUrl);
        this.tokens = tokens;
    }
    @Override
    public List<UUID> getRoomIds(UUID propertyId) {
        if (propertyId == null) {
            throw new IllegalArgumentException(
                    "propertyId is required");
        }
        URI endpoint = baseUrl.resolve(
                "/internal/properties/"
                        + propertyId
                        + "/room-ids");
        try {
            UUID[] roomIds = tokens.withAccessToken(
                    token -> {
                        try {
                            return http.get(
                                    endpoint,
                                    token,
                                    UUID[].class);
                        } catch (
                                RentalWorkloadHttpClient
                                    .NotFoundUpstreamException ex) {
                            throw new ResponseStatusException(
                                    HttpStatus.NOT_FOUND,
                                    "Property not found");
                        }
                    });
            if (roomIds == null
                    || Arrays.stream(roomIds)
                            .anyMatch(id -> id == null)) {
                throw unavailable();
            }
            return Arrays.stream(roomIds)
                    .distinct()
                    .toList();
        } catch (FinanceEvidenceUnavailableException ex) {
            throw unavailable();
        }
    }
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Property room lookup unavailable");
    }
}
