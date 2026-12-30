package com.rental.rental.property;

import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import com.rental.rental.integration.RentalWorkloadHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = {"app.workload.enabled", "app.property.occupancy-history.contract-confirmed"},
        havingValue = "true")
public class PropertyOccupancyHistoryClient {
    private final RentalWorkloadHttpClient http;
    private final WorkloadTokenClient tokens;
    private final URI baseUrl;

    public PropertyOccupancyHistoryClient(RentalWorkloadHttpClient http, WorkloadTokenClient tokens,
            @Value("${app.property.base-url}") String baseUrl) {
        this.http = http;
        this.tokens = tokens;
        this.baseUrl = RentalWorkloadHttpClient.checkedBaseUrl(baseUrl);
    }

    public History getHistory(UUID propertyId, Instant occurredAt) {
        var uri = baseUrl.resolve("/internal/properties/" + propertyId + "/occupancy-history?occurredAt=" + occurredAt);
        try {
            return tokens.withOccupancyHistoryToken(token -> readHistory(uri, token, propertyId, occurredAt));
        } catch (FinanceEvidenceUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Property occupancy history unavailable");
        }
    }

    private History readHistory(URI uri, String token, UUID propertyId, Instant occurredAt) {
        try {
            var response = http.getStrictJson(uri, token);
            var echoedTime = instant(response, "occurredAt");
            var coverageFrom = instant(response, "coverageFrom");
            var candidates = response.path("candidateOccupancies");
            if (!propertyId.equals(uuid(response, "propertyId")) || !occurredAt.equals(echoedTime)
                    || coverageFrom.isAfter(occurredAt) || !candidates.isArray()) {
                throw new IllegalArgumentException();
            }

            var occupancies = new ArrayList<Occupancy>();
            var occupancyIds = new HashSet<UUID>();
            var contractIds = new HashSet<UUID>();
            for (var candidate : candidates) {
                var release = candidate.path("releasedAt");
                var occupancy = new Occupancy(uuid(candidate, "occupancyId"), uuid(candidate, "contractId"),
                        uuid(candidate, "propertyId"), uuid(candidate, "roomId"), uuid(candidate, "tenantUserId"),
                        instant(candidate, "occupiedAt"),
                        release.isMissingNode() || release.isNull() ? null : instant(candidate, "releasedAt"));
                if (!propertyId.equals(occupancy.propertyId())
                        || !occupancyIds.add(occupancy.occupancyId()) || !contractIds.add(occupancy.contractId())
                        || (occupancy.releasedAt() != null && occupancy.releasedAt().isBefore(occupancy.occupiedAt()))) {
                    throw new IllegalArgumentException();
                }
                occupancies.add(occupancy);
            }
            return new History(echoedTime, coverageFrom, List.copyOf(occupancies));
        } catch (RentalWorkloadHttpClient.ConflictUpstreamException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Property occupancy history coverage incomplete");
        } catch (RentalWorkloadHttpClient.InvalidUpstreamResponseException
                | java.time.DateTimeException | IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Invalid Property occupancy history");
        }
    }

    private static UUID uuid(JsonNode node, String field) {
        String value = string(node, field);
        UUID id = UUID.fromString(value);
        if (!id.toString().equalsIgnoreCase(value)) {
            throw new IllegalArgumentException();
        }
        return id;
    }

    private static Instant instant(JsonNode node, String field) {
        OffsetDateTime time = OffsetDateTime.parse(string(node, field));
        if (!ZoneOffset.UTC.equals(time.getOffset())) {
            throw new IllegalArgumentException();
        }
        return time.toInstant();
    }

    private static String string(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isTextual()) {
            throw new IllegalArgumentException();
        }
        return value.asString();
    }

    public record History(Instant occurredAt, Instant coverageFrom, List<Occupancy> candidateOccupancies) {}

    public record Occupancy(UUID occupancyId, UUID contractId, UUID propertyId, UUID roomId, UUID tenantUserId,
                            Instant occupiedAt, Instant releasedAt) {}
}
