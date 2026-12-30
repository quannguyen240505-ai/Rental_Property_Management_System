package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;

import com.rental.billing.service.PropertyPricingClient;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DefaultOAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthentication;
import org.springframework.web.server.ResponseStatusException;

class PropertyPricingClientTest {
    @Test
    void forwardsOwnerBearerAndRequiresOnePolicyCoveringThePeriodStart() throws Exception {
        UUID propertyId = UUID.randomUUID();
        UUID policyId = UUID.randomUUID();
        var periodStart = LocalDate.of(2026, 12, 1);
        String policy = """
                {"policyId":"%s","version":5,"effectiveFrom":"2026-12-01","effectiveTo":"2027-01-01",
                 "changeReason":"Published rates","items":[
                   {"chargeCode":"INTERNET_WASTE","lineType":"SERVICE_FEE","description":"Internet and waste",
                    "unit":"PERSON_MONTH","unitPrice":50000}]}
                """.formatted(policyId);
        var policies = new AtomicReference<>(policy);
        var target = new AtomicReference<String>();
        var bearer = new AtomicReference<String>();
        var fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/", exchange -> {
            try (exchange) {
                target.set(exchange.getRequestURI().toString());
                bearer.set(exchange.getRequestHeaders().getFirst("Authorization"));
                byte[] response = """
                        {"propertyId":"%s","currency":"VND","policies":[%s]}
                        """.formatted(propertyId, policies.get()).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        fixture.start();
        try {
            String subject = UUID.randomUUID().toString();
            List<GrantedAuthority> roles = List.of(new SimpleGrantedAuthority("ROLE_OWNER"));
            var auth = new BearerTokenAuthentication(new DefaultOAuth2AuthenticatedPrincipal(subject,
                    Map.of("sub", subject), roles),
                    new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "fixture", null, null), roles);
            var client = new PropertyPricingClient("http://127.0.0.1:" + fixture.getAddress().getPort());
            assertEquals(policyId, client.atPeriodStart(propertyId, periodStart, auth).policyId());
            assertEquals("/api/properties/" + propertyId + "/pricing?from=2026-12-01&to=2026-12-02", target.get());
            assertEquals("Bearer fixture", bearer.get());
            for (String unusable : List.of("", policy + "," + policy,
                    policy.replace("2026-12-01", "2026-12-02"))) {
                policies.set(unusable);
                assertEquals("PROPERTY_PRICING_COVERAGE_REQUIRED", assertThrows(ResponseStatusException.class,
                        () -> client.atPeriodStart(propertyId, periodStart, auth)).getReason());
            }
        } finally {
            fixture.stop(0);
        }
    }
}