package com.rental.property.integration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.rental.property.integration.PropertyWorkloadTokenClient.Client.CUSTOMER_NAMES;

/** Names are queried only for IDs selected by Property after its user and assignment checks. */
@Component
public class AuthCustomerNames {
    private static final int BATCH_LIMIT = 100;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final PropertyWorkloadHttp http = new PropertyWorkloadHttp();
    private final PropertyWorkloadTokenClient tokens;
    private final URI endpoint;

    public AuthCustomerNames(
            @Value("${WORKLOAD_PROPERTY_CUSTOMER_NAMES_AUTH_BASE_URL:http://localhost:8081}") String authBase,
            @Value("${WORKLOAD_PROPERTY_CUSTOMER_NAMES_CLIENT_SECRET:}") String secret) {
        endpoint = PropertyWorkloadHttp.baseUri(authBase).resolve("/internal/auth/customer-display-names");
        tokens = secret.isBlank() ? null
                : new PropertyWorkloadTokenClient(authBase, Map.of(CUSTOMER_NAMES, secret), http, Clock.systemUTC());
    }

    record DisplayName(UUID id, String fullName) {}

    public Map<UUID, String> read(Collection<UUID> customerIds) {
        if (tokens == null || customerIds.isEmpty()) return Map.of();
        var ids = List.copyOf(new LinkedHashSet<>(customerIds));
        var names = new HashMap<UUID, String>();
        for (int start = 0; start < ids.size(); start += BATCH_LIMIT) {
            var batch = ids.subList(start, Math.min(start + BATCH_LIMIT, ids.size()));
            try {
                var token = tokens.token(CUSTOMER_NAMES);
                var request = HttpRequest.newBuilder(endpoint).timeout(PropertyWorkloadHttp.TIMEOUT)
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("ids", batch))))
                        .build();
                var reply = http.send(request, 131072);
                if (reply.status() == 401) tokens.invalidate(CUSTOMER_NAMES, token);
                if (reply.status() != 200) break;
                var result = JSON.readValue(reply.body(), DisplayName[].class);
                if (result == null || result.length > batch.size()) break;
                var found = new HashMap<UUID, String>();
                for (var row : result) {
                    if (row == null || !batch.contains(row.id()) || row.fullName() == null
                            || row.fullName().isBlank() || row.fullName().length() > 120
                            || found.putIfAbsent(row.id(), row.fullName()) != null) {
                        // Ignore an invalid batch. No unrequested identities leave this client.
                        return Map.copyOf(names);
                    }
                }
                names.putAll(found);
            } catch (RuntimeException unavailable) {
                // Keep the authorized workflow usable during an Auth lookup failure.
                break;
            }
        }
        return Map.copyOf(names);
    }
}
