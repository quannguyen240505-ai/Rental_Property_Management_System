package com.rental.property.notification;

import com.rental.property.integration.PropertyWorkloadHttp;
import com.rental.property.integration.PropertyWorkloadTokenClient;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;
import com.rental.property.integration.PropertyWorkloadTokenClient.Client;

/** Read-only adapters. An unavailable or invalid response is never an empty successful lookup. */
final class PropertyRecipientLookup {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final URI auth, rental;
    private final PropertyWorkloadTokenClient tokens;
    private final PropertyWorkloadHttp http;

    PropertyRecipientLookup(String authBase, String rentalBase, PropertyWorkloadTokenClient tokens,
                            PropertyWorkloadHttp http) {
        auth = PropertyWorkloadHttp.baseUri(authBase);
        rental = PropertyWorkloadHttp.baseUri(rentalBase);
        this.tokens = tokens; this.http = http;
    }

    UUID owner() {
        var response = get(auth.resolve("/internal/auth/owner"), Client.OWNER, 65536);
        if (response.status() == 404) throw new PropertyWorkloadHttp.Failure("OWNER_NOT_FOUND");
        if (response.status() == 409) throw new PropertyWorkloadHttp.Failure("OWNER_DATA_CONFLICT");
        requireSuccess(response);
        try {
            Map<?, ?> body = JSON.readValue(response.body(), Map.class);
            return uuid(body.get("ownerUserId"));
        } catch (RuntimeException ex) { throw new PropertyWorkloadHttp.Failure("INVALID_RESPONSE"); }
    }

    List<UUID> tenants(UUID propertyId, Instant occurredAt) {
        Objects.requireNonNull(propertyId); Objects.requireNonNull(occurredAt);
        var asOf = occurredAt.atZone(ZoneId.of("Asia/Ho_Chi_Minh")).toLocalDate();
        var response = get(rental.resolve("/internal/properties/" + propertyId + "/tenant-user-ids?asOf=" + asOf
                + "&occurredAt=" + occurredAt), Client.RENTAL, 1048576);
        requireSuccess(response);
        try {
            Map<?, ?> body = JSON.readValue(response.body(), Map.class);
            // A date-only response cannot establish occupancy at the time of publication.
            if (!propertyId.equals(uuid(body.get("propertyId"))) || !asOf.toString().equals(body.get("asOf"))
                    || !(body.get("occurredAt") instanceof String instant) || !occurredAt.equals(Instant.parse(instant))
                    || !(body.get("tenantUserIds") instanceof List<?> ids)) throw new IllegalArgumentException();
            var distinct = new TreeSet<UUID>();
            for (Object id : ids) distinct.add(uuid(id));
            return List.copyOf(distinct);
        } catch (RuntimeException ex) { throw new PropertyWorkloadHttp.Failure("INVALID_RESPONSE"); }
    }

    private PropertyWorkloadHttp.Reply get(URI uri, Client client, int limit) {
        for (int attempt = 0; attempt < 2; attempt++) {
            String token = tokens.token(client);
            var reply = http.send(HttpRequest.newBuilder(uri).timeout(PropertyWorkloadHttp.TIMEOUT)
                    .header("Authorization", "Bearer " + token).header("Accept", "application/json").GET().build(), limit);
            if (reply.status() != 401) return reply;
            tokens.invalidate(client, token);
            if (attempt == 1) return reply;
        }
        throw new IllegalStateException("Unreachable");
    }

    private static void requireSuccess(PropertyWorkloadHttp.Reply reply) {
        if (reply.status() != 200) throw new PropertyWorkloadHttp.Failure("LOOKUP_HTTP_" + reply.status());
    }

    private static UUID uuid(Object value) {
        if (!(value instanceof String text)) throw new IllegalArgumentException();
        UUID id = UUID.fromString(text);
        if (!id.toString().equalsIgnoreCase(text)) throw new IllegalArgumentException();
        return id;
    }
}
