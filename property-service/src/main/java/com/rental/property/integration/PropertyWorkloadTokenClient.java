package com.rental.property.integration;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.EnumMap;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/** One cache and renewal lock per allowlisted (client, audience, scope) identity. */
public final class PropertyWorkloadTokenClient {
    public enum Client {
        OWNER("property-owner-lookup", "auth-service", "auth.owner.read"),
        RENTAL("property-rental-lookup", "rental-service", "rental.tenants.read"),
        CUSTOMER_NAMES("property-customer-names", "auth-service", "auth.customer-names.read"),
        HOLD_APPROVAL("property-payment-hold-approval", "payment-service", "payment.room-hold-deposits.read"),
        ROOM_SEARCH("property-ai-room-search", "ai-service", "ai.rooms.search");
        final String id, audience, scope;
        Client(String id, String audience, String scope) {
            this.id = id; this.audience = audience; this.scope = scope;
        }
    }
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final class Slot {
        String token;
        Instant expiresAt = Instant.EPOCH;
    }
    private final URI tokenUri;
    private final Map<Client, String> secrets;
    private final Map<Client, Slot> slots = new EnumMap<>(Client.class);
    private final PropertyWorkloadHttp http;
    private final Clock clock;

    public PropertyWorkloadTokenClient(String authBase, Map<Client, String> secrets,
                                PropertyWorkloadHttp http, Clock clock) {
        tokenUri = PropertyWorkloadHttp.baseUri(authBase).resolve("/oauth2/token");
        this.secrets = Map.copyOf(secrets);
        this.http = http; this.clock = clock;
        this.secrets.forEach((client, secret) -> {
            if (secret.isBlank()) {
                throw new IllegalArgumentException("Missing workload credential: " + client.id);
            }
            slots.put(client, new Slot());
        });
    }

    public String token(Client client) {
        Slot slot = slots.get(client);
        if (slot == null) throw new PropertyWorkloadHttp.Failure("WORKLOAD_CLIENT_NOT_CONFIGURED");
        synchronized (slot) {
            Instant started = clock.instant();
            if (slot.token != null && slot.expiresAt.isAfter(started.plusSeconds(30))) return slot.token;
            slot.token = null;
            String basic = encode(client.id) + ":" + encode(secrets.get(client));
            var request = HttpRequest.newBuilder(tokenUri).timeout(PropertyWorkloadHttp.TIMEOUT)
                    .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(basic.getBytes(StandardCharsets.UTF_8)))
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials&scope="
                            + encode(client.scope) + "&audience=" + encode(client.audience))).build();
            var response = http.send(request, 65536);
            if (response.status() == 401) throw new PropertyWorkloadHttp.Failure("INVALID_CLIENT");
            if (response.status() == 400) {
                String code = "TOKEN_REQUEST_REJECTED";
                try {
                    Map<?, ?> error = JSON.readValue(response.body(), Map.class);
                    if ("invalid_scope".equals(error.get("error"))) code = "INVALID_SCOPE";
                    else if ("invalid_client".equals(error.get("error"))) code = "INVALID_CLIENT";
                } catch (RuntimeException ignored) { /* Never echo upstream content. */ }
                throw new PropertyWorkloadHttp.Failure(code);
            }
            if (response.status() != 200) throw new PropertyWorkloadHttp.Failure("TOKEN_UNAVAILABLE");
            try {
                Map<?, ?> body = JSON.readValue(response.body(), Map.class);
                if (!(body.get("access_token") instanceof String token) || token.isBlank()
                        || !token.matches("[A-Za-z0-9._~+/-]+=*")
                        || !(body.get("token_type") instanceof String type) || !"Bearer".equalsIgnoreCase(type)
                        || !client.scope.equals(body.get("scope"))
                        || !(body.get("expires_in") instanceof Integer || body.get("expires_in") instanceof Long))
                    throw new IllegalArgumentException();
                long ttl = ((Number) body.get("expires_in")).longValue();
                if (ttl < 1 || ttl > 3600) throw new IllegalArgumentException();
                // Use request start rather than response receipt to avoid extending token lifetime.
                Instant expires = started.plusSeconds(ttl);
                if (!expires.isAfter(clock.instant())) throw new IllegalArgumentException();
                if (expires.isAfter(clock.instant().plusSeconds(30))) {
                    slot.token = token; slot.expiresAt = expires;
                }
                return token;
            } catch (RuntimeException ex) {
                throw new PropertyWorkloadHttp.Failure("INVALID_TOKEN_RESPONSE");
            }
        }
    }

    public void invalidate(Client client, String rejected) {
        Slot slot = slots.get(client);
        synchronized (slot) {
            if (rejected != null && rejected.equals(slot.token)) slot.token = null;
        }
    }
    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
}
