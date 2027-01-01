package com.rental.ai.integration;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import com.rental.ai.exception.RoomSnapshotFailure;
import com.rental.ai.util.RoomJson;
import com.rental.ai.util.RoomText;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;

@Component
public class RoomSnapshotClient {
    private static final String CLIENT = "ai-property-room-sync";
    private static final String SCOPE = "property.rooms.search-snapshot.read";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private final RoomHttp http;
    private final URI snapshotUri;
    private final URI tokenUri;
    private final String secret;
    private final Clock clock;
    private String cachedToken;
    private Instant refreshAt = Instant.EPOCH;

    @Autowired
    RoomSnapshotClient(RoomHttp http, @Value("${app.ai.rooms.property-base-url}") String propertyBase,
            @Value("${app.ai.rooms.token-base-url}") String authBase,
            @Value("${app.ai.rooms.sync-client-secret}") String secret) {
        this(http, propertyBase, authBase, secret, Clock.systemUTC());
    }

    RoomSnapshotClient(RoomHttp http, String propertyBase, String authBase, String secret, Clock clock) {
        snapshotUri = RoomHttp.baseUrl(propertyBase).resolve("/internal/rooms/search-snapshot");
        tokenUri = RoomHttp.baseUrl(authBase).resolve("/oauth2/token");
        this.http = http;
        this.secret = secret;
        this.clock = clock;
    }

    public List<RoomText> read() {
        try {
            String token = accessToken();
            var request = HttpRequest.newBuilder(snapshotUri).timeout(TIMEOUT)
                    .header("Accept", "application/json").header("Authorization", "Bearer " + token).GET().build();
            var response = http.exchange(request, 8 * 1024 * 1024, TIMEOUT);
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                invalidate(token);
                throw new RoomSnapshotFailure("PROPERTY_SNAPSHOT_AUTH_REJECTED");
            }
            if (response.statusCode() != 200) throw new RoomSnapshotFailure("PROPERTY_SNAPSHOT_UNAVAILABLE");
            return RoomText.snapshot(RoomJson.MAPPER.readTree(response.body()));
        } catch (RoomHttp.TransportFailure ex) {
            throw new RoomSnapshotFailure("PROPERTY_SNAPSHOT_TIMEOUT_OR_UNAVAILABLE");
        } catch (JacksonException ex) {
            throw new RoomSnapshotFailure("INVALID_PROPERTY_SNAPSHOT");
        }
    }

    private synchronized String accessToken() {
        if (secret.isBlank()) throw new RoomSnapshotFailure("ROOM_SYNC_CREDENTIALS_MISSING");
        Instant now = clock.instant();
        if (cachedToken != null && now.isBefore(refreshAt)) return cachedToken;
        cachedToken = null;
        String basic = Base64.getEncoder().encodeToString((CLIENT + ":" + encode(secret)).getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(tokenUri).timeout(TIMEOUT)
                .header("Authorization", "Basic " + basic)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "grant_type=client_credentials&audience=property-service&scope=" + encode(SCOPE))).build();
        try {
            var response = http.exchange(request, 32768, TIMEOUT);
            if (response.statusCode() == 400 || response.statusCode() == 401 || response.statusCode() == 403) {
                throw new RoomSnapshotFailure("ROOM_SYNC_TOKEN_GRANT_REJECTED");
            }
            if (response.statusCode() != 200) throw new RoomSnapshotFailure("ROOM_SYNC_TOKEN_SERVICE_UNAVAILABLE");
            var body = RoomJson.MAPPER.readTree(response.body());
            if (body == null) throw new RoomSnapshotFailure("INVALID_ROOM_SYNC_TOKEN_RESPONSE");
            String token = body.path("access_token").asText("");
            var expires = body.path("expires_in");
            int ttl = expires.isIntegralNumber() && expires.canConvertToInt() ? expires.intValue() : 0;
            if (token.length() > 8192 || !token.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")
                    || !body.path("token_type").asText("").equalsIgnoreCase("Bearer")
                    || !SCOPE.equals(body.path("scope").asText("")) || ttl < 1 || ttl > 3600) {
                throw new RoomSnapshotFailure("INVALID_ROOM_SYNC_TOKEN_RESPONSE");
            }
            if (ttl > 30) {
                cachedToken = token;
                refreshAt = now.plusSeconds(ttl - 30);
            }
            return token;
        } catch (RoomHttp.TransportFailure ex) {
            throw new RoomSnapshotFailure("ROOM_SYNC_TOKEN_SERVICE_UNAVAILABLE");
        } catch (JacksonException ex) {
            throw new RoomSnapshotFailure("INVALID_ROOM_SYNC_TOKEN_RESPONSE");
        }
    }

    private synchronized void invalidate(String rejected) {
        if (rejected.equals(cachedToken)) cachedToken = null;
    }

    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
}
