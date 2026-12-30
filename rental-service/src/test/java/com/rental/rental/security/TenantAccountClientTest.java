package com.rental.rental.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TenantAccountClientTest {
    private final UUID target = UUID.randomUUID();
    private final RestTemplate http = new RestTemplate();
    private final MockRestServiceServer auth = MockRestServiceServer.bindTo(http).build();
    private final TenantAccountClient client = new TenantAccountClient(http, URI.create("http://auth/internal/auth/introspect"));

    @ParameterizedTest
    @ValueSource(strings = {"CUSTOMER", "TENANT"})
    void acceptsActiveTenantAccountUsingOwnerIdentity(String role) {
        expectLookup().andRespond(withSuccess(account(target, role, "ACTIVE"), MediaType.APPLICATION_JSON));

        client.requireEligible(target, "Bearer owner-fixture");

        auth.verify();
    }

    @ParameterizedTest
    @CsvSource({"LOCKED,CUSTOMER", "ACTIVE,OWNER", "ACTIVE,STAFF"})
    void rejectsIneligibleAccount(String status, String role) {
        expectLookup().andRespond(withSuccess(account(target, role, status), MediaType.APPLICATION_JSON));
        assertStatus(422);
    }

    @ParameterizedTest
    @CsvSource({"401,401", "403,403", "404,404", "500,503", "302,503"})
    void failsClosedOnAuthErrors(int upstreamStatus, int expectedStatus) {
        expectLookup().andRespond(withStatus(HttpStatus.valueOf(upstreamStatus)));
        assertStatus(expectedStatus);
    }

    @Test
    void rejectsResponseForDifferentAccount() {
        expectLookup().andRespond(withSuccess(account(UUID.randomUUID(), "CUSTOMER", "ACTIVE"), MediaType.APPLICATION_JSON));
        assertStatus(503);
    }

    private org.springframework.test.web.client.ResponseActions expectLookup() {
        return auth.expect(requestTo("http://auth/api/users/" + target))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer owner-fixture"));
    }

    private void assertStatus(int status) {
        var failure = assertThrows(ResponseStatusException.class,
                () -> client.requireEligible(target, "Bearer owner-fixture"));
        assertEquals(status, failure.getStatusCode().value());
        auth.verify();
    }

    private static String account(UUID userId, String role, String status) {
        return """
                {"id":"%s","role":"%s","status":"%s","googleLinked":false}
                """.formatted(userId, role, status);
    }
}
