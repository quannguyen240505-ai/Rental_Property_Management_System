package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;

import com.rental.billing.service.RentalBillingContextClient;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.DefaultOAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthentication;
import org.springframework.web.server.ResponseStatusException;

class RentalBillingContextClientTest {
    private static final UUID CONTRACT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID PROPERTY = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID ROOM = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final String USER = "44444444-4444-4444-8444-444444444444";
    private static final String FINGERPRINT = "sha256:a1bf00ac80cbf2c9a0408fba8afaeb62b0efd1af3e7d2d4ef813b7c9cf69a748";
    // The supplied fingerprint uses Rental's canonical ascending occupancy order.
    private static final String VALID = """
            {"contractId":"%s","propertyId":"%s","roomId":"%s","tenantUserId":"%s","contractStatus":"ACTIVE",
             "startDate":"2026-01-31","endDate":"2026-03-15","periodNumber":2,
             "periodStart":"2026-02-28","periodEndExclusive":"2026-03-31","billableUntilExclusive":"2026-03-15",
             "rentAmount":3100000,"termsVersion":1,"occupants":[
              {"occupantId":"66666666-6666-4666-8666-666666666666","occupiedFrom":"2026-03-01","occupiedToExclusive":"2026-03-15"},
              {"occupantId":"55555555-5555-4555-8555-555555555555","occupiedFrom":"2026-02-28","occupiedToExclusive":"2026-03-15"}],
             "contextFingerprint":"%s","applicableFees":["PARKING","INTERNET_WASTE"],
             "applicableFeesStatus":"CONFIRMED","applicableFeesVersion":1,
             "applicableFeesFingerprint":"e4df12f89de21f63957d987fc0613465eb772345168824bedf43f0c14c04aefc"}
            """.formatted(CONTRACT, PROPERTY, ROOM, USER, FINGERPRINT);

    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<String> body = new AtomicReference<>(VALID);
    private final AtomicReference<String> request = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private HttpServer fixture;
    private RentalBillingContextClient client;

    @BeforeEach
    void startRental() throws Exception {
        fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                request.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("Location", "/redirect");
                exchange.sendResponseHeaders(status.get(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        fixture.start();
        client = new RentalBillingContextClient("http://127.0.0.1:" + fixture.getAddress().getPort());
    }

    @AfterEach
    void stopRental() {
        fixture.stop(0);
    }

    @Test
    void forwardsTheAuthenticatedOwnerAndStaffUserJwt() {
        for (String role : List.of("OWNER", "STAFF")) {
            var context = client.fetch(CONTRACT, ROOM, PROPERTY, 2, actor(role));
            assertEquals(FINGERPRINT, context.contextFingerprint());
            assertEquals(List.of("PARKING", "INTERNET_WASTE"), context.applicableFees());
            assertEquals("CONFIRMED", context.applicableFeesStatus());
            assertEquals(1L, context.applicableFeesVersion());
            assertEquals("e4df12f89de21f63957d987fc0613465eb772345168824bedf43f0c14c04aefc", context.applicableFeesFingerprint());
            assertEquals("GET /api/contracts/" + CONTRACT + "/billing-context?periodNumber=2", request.get());
            assertEquals("Bearer user-" + role, authorization.get());
        }
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> client.fetch(CONTRACT, ROOM, PROPERTY, 2, actor("TENANT"))).getStatusCode().value());
        assertEquals(2, calls.get());
    }

    @Test
    void rejectsRentalConflictAndRedirectWithoutTryingAnotherRequest() {
        status.set(409);
        assertRejected(409);
        status.set(302);
        assertRejected(502);
        assertEquals(2, calls.get());
    }

    @Test
    void rejectsIdentityTermsCertificationAndFingerprintMismatches() {
        for (String invalid : List.of(
                VALID.replace(CONTRACT.toString(), UUID.randomUUID().toString()),
                VALID.replace(ROOM.toString(), UUID.randomUUID().toString()),
                VALID.replace(PROPERTY.toString(), UUID.randomUUID().toString()),
                VALID.replace("\"periodNumber\":2", "\"periodNumber\":1"),
                VALID.replace("\"termsVersion\":1", "\"termsVersion\":0"),
                VALID.replace("\"termsVersion\":1", "\"termsVersion\":2"),
                VALID.replace("\"termsVersion\":1,", ""),
                VALID.replace(FINGERPRINT, "sha256:" + "f".repeat(64)),
                VALID.replace("\"" + FINGERPRINT + "\"", "null"),
                VALID.replaceFirst("(?s)\"occupants\":\\[.*?\\]", "\"occupants\":[]"))) {
            body.set(invalid);
            assertRejected(409);
        }
    }

    private void assertRejected(int expectedStatus) {
        var error = assertThrows(ResponseStatusException.class,
                () -> client.fetch(CONTRACT, ROOM, PROPERTY, 2, actor("OWNER")));
        assertEquals(expectedStatus, error.getStatusCode().value());
    }

    private BearerTokenAuthentication actor(String role) {
        List<GrantedAuthority> authorities = List.of(new SimpleGrantedAuthority("ROLE_" + role));
        return new BearerTokenAuthentication(new DefaultOAuth2AuthenticatedPrincipal(USER, Map.of("sub", USER), authorities),
                new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "user-" + role, null, null), authorities);
    }
}
