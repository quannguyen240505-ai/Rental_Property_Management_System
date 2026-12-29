package com.rental.property.notification;

import com.rental.property.integration.PropertyWorkloadHttp;
import com.rental.property.integration.PropertyWorkloadTokenClient;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static com.rental.property.integration.PropertyWorkloadTokenClient.Client.*;
import static org.junit.jupiter.api.Assertions.*;

class PropertyRecipientLookupTest {
    private final UUID property = UUID.randomUUID(), owner = UUID.randomUUID(), tenant = UUID.randomUUID();
    private final LocalDate date = LocalDate.of(2027, 1, 1);
    private final Instant occurredAt = Instant.parse("2026-12-31T17:00:00.123456Z");
    private final String ownerSecret = "test:secret +/?\u00eb";
    private final AtomicInteger grants = new AtomicInteger(), lookups = new AtomicInteger(), redirected = new AtomicInteger();
    private final AtomicReference<String> basic = new AtomicReference<>(), form = new AtomicReference<>(), bearer = new AtomicReference<>(), path = new AtomicReference<>(), key = new AtomicReference<>();
    private final MutableClock clock = new MutableClock();
    private HttpServer server;
    private PropertyWorkloadTokenClient tokens;
    private PropertyRecipientLookup lookup;
    private String base;
    private volatile int tokenStatus = 200, lookupStatus = 200, ttl = 300;
    private volatile boolean rejectFirst, wrongScope;
    private volatile String body;

    @BeforeEach void setup() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth2/token", ex -> {
            int n = grants.incrementAndGet();
            basic.set(ex.getRequestHeaders().getFirst("Authorization"));
            String request = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            form.set(request);
            String scope = request.contains("scope=auth.owner.read") ? "auth.owner.read" : "rental.tenants.read";
            if (wrongScope) scope = "unexpected.scope";
            if (tokenStatus == 302) ex.getResponseHeaders().set("Location", "/redirect");
            reply(ex, tokenStatus, tokenStatus == 200 ? "{\"access_token\":\"token-" + n
                    + "\",\"token_type\":\"Bearer\",\"expires_in\":" + ttl + ",\"scope\":\"" + scope + "\"}"
                    : "{\"error\":\"invalid_scope\"}");
        });
        server.createContext("/internal/", ex -> {
            int n = lookups.incrementAndGet();
            bearer.set(ex.getRequestHeaders().getFirst("Authorization"));
            key.set(ex.getRequestHeaders().getFirst("X-Service-Key"));
            path.set(ex.getRequestURI().toString());
            int status = rejectFirst && n == 1 ? 401 : lookupStatus;
            if (status == 302) ex.getResponseHeaders().set("Location", "/redirect");
            String fallback = ex.getRequestURI().getPath().endsWith("/owner")
                    ? "{\"ownerUserId\":\"" + owner + "\"}" : tenants("[\"" + tenant + "\",\"" + tenant + "\"]");
            reply(ex, status, body == null ? fallback : body);
        });
        server.createContext("/redirect", ex -> { redirected.incrementAndGet(); reply(ex, 200, "{}"); });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        var http = new PropertyWorkloadHttp();
        tokens = new PropertyWorkloadTokenClient(base, Map.of(OWNER, ownerSecret, RENTAL, "rental-test-only"), http, clock);
        lookup = new PropertyRecipientLookup(base, base, tokens, http);
    }
    @AfterEach void stop() { if (server != null) server.stop(0); }

    @Test void ownerUsesEncodedBasicAndExactScope() {
        assertEquals(owner, lookup.owner());
        String credentials = "property-owner-lookup:" + URLEncoder.encode(ownerSecret, StandardCharsets.UTF_8);
        assertEquals("Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)), basic.get());
        assertEquals("grant_type=client_credentials&scope=auth.owner.read&audience=auth-service", form.get());
        assertEquals("/internal/auth/owner", path.get());
        assertEquals("Bearer token-1", bearer.get()); assertNull(key.get());
    }
    @Test void tenantUsesExactScopeAndEchoesPropertyDateAndPublicationInstant() {
        assertEquals(List.of(tenant), lookup.tenants(property, occurredAt));
        assertEquals("grant_type=client_credentials&scope=rental.tenants.read&audience=rental-service", form.get());
        assertEquals("/internal/properties/" + property + "/tenant-user-ids?asOf=" + date + "&occurredAt=" + occurredAt, path.get());
        assertEquals("Bearer token-1", bearer.get()); assertNull(key.get());
        assertEquals("Basic " + Base64.getEncoder().encodeToString("property-rental-lookup:rental-test-only".getBytes(StandardCharsets.UTF_8)), basic.get());
    }
    @Test void isolatedCachesAndEarlyRenewal() {
        assertEquals("token-1", tokens.token(OWNER)); assertEquals("token-2", tokens.token(RENTAL));
        clock.advance(269); assertEquals("token-1", tokens.token(OWNER));
        clock.advance(1); assertEquals("token-3", tokens.token(OWNER));
        assertEquals("token-4", tokens.token(RENTAL)); assertEquals(4, grants.get());
    }
    @Test void shortTtlIsNotCached() {
        ttl = 30;
        assertNotEquals(tokens.token(OWNER), tokens.token(OWNER)); assertEquals(2, grants.get());
    }
    @Test void concurrentSuccessfulRenewalIsShared() throws Exception {
        try (var pool = Executors.newFixedThreadPool(8)) {
            var start = new CountDownLatch(1);
            var results = new ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 8; i++) results.add(pool.submit(() -> {
                assertTrue(start.await(3, TimeUnit.SECONDS)); return tokens.token(OWNER);
            }));
            start.countDown();
            for (var result : results) assertEquals("token-1", result.get(8, TimeUnit.SECONDS));
            assertEquals(1, grants.get());
        }
    }
    @Test void invalidationDoesNotEvictNewToken() {
        String old = tokens.token(OWNER); tokens.invalidate(OWNER, old);
        String fresh = tokens.token(OWNER); tokens.invalidate(OWNER, old);
        assertEquals(fresh, tokens.token(OWNER)); assertEquals(2, grants.get());
    }
    @Test void retries401ExactlyOnce() {
        rejectFirst = true;
        assertEquals(owner, lookup.owner()); assertEquals(2, grants.get()); assertEquals(2, lookups.get());
        assertEquals("Bearer token-2", bearer.get());
    }
    @Test void persistent401StopsAfterTwoCalls() {
        lookupStatus = 401;
        fails("LOOKUP_HTTP_401", () -> lookup.owner()); assertEquals(2, grants.get()); assertEquals(2, lookups.get());
    }
    @Test void forbiddenNotFoundAndConflictDoNotBecomeRecipients() {
        lookupStatus = 403; fails("LOOKUP_HTTP_403", () -> lookup.owner());
        lookupStatus = 404; fails("OWNER_NOT_FOUND", () -> lookup.owner());
        lookupStatus = 409; fails("OWNER_DATA_CONFLICT", () -> lookup.owner());
        lookupStatus = 503; fails("LOOKUP_HTTP_503", () -> lookup.tenants(property, occurredAt));
        assertEquals(4, lookups.get()); assertEquals(2, grants.get());
    }
    @Test void validEmptyTenantListIsSuccess() {
        body = tenants("[]"); assertEquals(List.of(), lookup.tenants(property, occurredAt));
    }
    @Test void rejectsInvalidTenantResponseAndWrongContext() {
        for (String invalid : List.of("[]", "{}", "null", tenants("null"), tenants("[null]"), tenants("[\"bad\"]"),
                tenants("[]").replace(property.toString(), UUID.randomUUID().toString()),
                tenants("[]").replace(date.toString(), "2027-01-02"),
                tenants("[]").replace(occurredAt.toString(), "2026-12-31T17:00:01Z"),
                tenants("[]").replace("\"occurredAt\":\"" + occurredAt + "\",", ""))) {
            body = invalid; fails("INVALID_RESPONSE", () -> lookup.tenants(property, occurredAt));
        }
    }
    @Test void publicationImmediatelyBeforeVietnamMidnightUsesPreviousDate() {
        var before = Instant.parse("2026-12-31T16:59:59.999999Z");
        body = tenants("[]").replace(date.toString(), "2026-12-31").replace(occurredAt.toString(), before.toString());
        assertEquals(List.of(), lookup.tenants(property, before));
        assertEquals("/internal/properties/" + property + "/tenant-user-ids?asOf=2026-12-31&occurredAt=" + before, path.get());
    }
    @Test void rejectsInvalidOwnerUuid() {
        body = "{\"ownerUserId\":\"1-1-1-1-1\"}"; fails("INVALID_RESPONSE", () -> lookup.owner());
    }
    @Test void rejectsInvalidTokenResponseAndAuthErrors() {
        wrongScope = true; fails("INVALID_TOKEN_RESPONSE", () -> lookup.owner());
        wrongScope = false; ttl = 3601; fails("INVALID_TOKEN_RESPONSE", () -> lookup.owner());
        ttl = 300; tokenStatus = 400; fails("INVALID_SCOPE", () -> lookup.owner());
        tokenStatus = 401; fails("INVALID_CLIENT", () -> lookup.owner());
        assertEquals(0, lookups.get());
    }
    @Test void redirectsNotFollowed() {
        tokenStatus = 302; fails("TOKEN_UNAVAILABLE", () -> lookup.owner());
        tokenStatus = 200; lookupStatus = 302; fails("LOOKUP_HTTP_302", () -> lookup.owner());
        assertEquals(0, redirected.get());
    }
    @Test void refusesInsecureOrAmbiguousBaseUrlsAndMissingCredentials() {
        for (String invalid : List.of("http://example.test", base + "/path", base + "?q=1", base + "#fragment"))
            assertThrows(IllegalArgumentException.class, () -> PropertyWorkloadHttp.baseUri(invalid));
        assertThrows(IllegalArgumentException.class, () -> new PropertyWorkloadTokenClient(base,
                Map.of(OWNER, "test-only", RENTAL, ""), new PropertyWorkloadHttp(), clock));
        assertEquals(0, grants.get());
    }
    @Test void responseSizeLimitFailsClosed() {
        body = "x".repeat(65537); fails("HTTP_UNAVAILABLE", () -> lookup.owner());
    }
    private String tenants(String ids) {
        return "{\"propertyId\":\"" + property + "\",\"asOf\":\"" + date + "\",\"occurredAt\":\""
                + occurredAt + "\",\"tenantUserIds\":" + ids + "}";
    }
    private static void fails(String code, Runnable call) {
        assertEquals(code, assertThrows(PropertyWorkloadHttp.Failure.class, call::run).getMessage());
    }
    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        try (ex) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length); ex.getResponseBody().write(bytes);
        }
    }
    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-11T00:00:00Z"));
        void advance(long seconds) { now.updateAndGet(i -> i.plusSeconds(seconds)); }
        @Override public Instant instant() { return now.get(); }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now.get(), zone); }
    }
}
