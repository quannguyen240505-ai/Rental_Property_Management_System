package com.rental.auth.service;

import com.rental.auth.exception.ApiException;
import com.rental.auth.workload.TenantVerifierWorkloadCredential;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RentalTenantRoleVerifierTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final UUID target = UUID.randomUUID();
    private final UUID contract = UUID.randomUUID();

    private Map<String, Object> eligible() {
        return new LinkedHashMap<>(Map.of(
                "eligible", true, "reasonCode", "ELIGIBLE", "targetUserId", target.toString(),
                "contractId", contract.toString(), "tenantProfileId", UUID.randomUUID().toString(),
                "contractVersion", 3, "activationOperationId", UUID.randomUUID().toString(),
                "occupancyId", UUID.randomUUID().toString(), "verifiedAt", Instant.now().toString()));
    }

    @Test
    void validEvidenceIsCorrelated() {
        var evidence = RentalTenantRoleVerifier.decode(JSON.valueToTree(eligible()), target, contract, Instant.now());
        assertEquals(target, evidence.targetUserId());
        assertEquals(contract, evidence.contractId());
        assertEquals(3L, evidence.contractVersion());
    }

    @Test
    void missingWrongOrStaleEvidenceFailsClosed() {
        for (var field : eligible().keySet()) {
            var missing = eligible();
            missing.remove(field);
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ApiException.class,
                    () -> RentalTenantRoleVerifier.decode(JSON.valueToTree(missing), target, contract,
                            Instant.now())).getStatus(), field);
        }
        for (var change : Map.<String, Object>of(
                "targetUserId", UUID.randomUUID().toString(), "contractId", UUID.randomUUID().toString(),
                "contractVersion", "3", "eligible", "true",
                "verifiedAt", Instant.now().minusSeconds(60).toString(),
                "tenantProfileId", "00000000-0000-0000-0000-000000000000").entrySet()) {
            var wrong = eligible();
            wrong.put(change.getKey(), change.getValue());
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ApiException.class,
                    () -> RentalTenantRoleVerifier.decode(JSON.valueToTree(wrong), target, contract,
                            Instant.now())).getStatus(), change.getKey());
        }
    }

    @Test
    void definitiveDenialIsNotAnEligibleResponse() {
        var result = JSON.valueToTree(Map.of("eligible", false, "reasonCode", "CONTRACT_NOT_ACTIVE"));
        assertEquals("RENTAL_NOT_ELIGIBLE", assertThrows(ApiException.class,
                () -> RentalTenantRoleVerifier.decode(result, target, contract, Instant.now())).getCode());
    }

    @Test
    void sendsDedicatedBearerAndExactBodyAndRejectsUpstreamErrors() throws Exception {
        var credential = mock(TenantVerifierWorkloadCredential.class);
        when(credential.issue()).thenReturn("synthetic-workload-token");
        var responseStatus = new java.util.concurrent.atomic.AtomicInteger(200);
        var rawBody = new AtomicReference<String>();
        var receivedToken = new AtomicReference<String>();
        var receivedBody = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/tenant-role/verify", exchange -> {
            try (exchange) {
                receivedToken.set(exchange.getRequestHeaders().getFirst("Authorization"));
                receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String custom = rawBody.get();
                byte[] bytes = (custom == null ? JSON.writeValueAsString(eligible()) : custom)
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(responseStatus.get(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var client = new RentalTenantRoleVerifier(credential, "http://127.0.0.1:" + server.getAddress().getPort());
            assertEquals(target, client.verify(target, contract).targetUserId());
            assertEquals("Bearer synthetic-workload-token", receivedToken.get());
            var request = JSON.readTree(receivedBody.get());
            assertEquals(java.util.Set.of("targetUserId", "contractId"), request.propertyNames());
            assertEquals(target.toString(), request.get("targetUserId").asString());
            assertEquals(contract.toString(), request.get("contractId").asString());
            for (int status : new int[]{400, 401, 403, 500, 503}) {
                responseStatus.set(status);
                assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ApiException.class,
                        () -> client.verify(target, contract)).getStatus());
            }
            responseStatus.set(409);
            assertEquals("RENTAL_EVIDENCE_CONFLICT", assertThrows(ApiException.class,
                    () -> client.verify(target, contract)).getCode());
            responseStatus.set(200);
            for (String malformed : new String[]{"not-json", "{\"eligible\":false,\"eligible\":true}", "x".repeat(8193)}) {
                rawBody.set(malformed);
                assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ApiException.class,
                        () -> client.verify(target, contract)).getStatus());
            }
        } finally {
            server.stop(0);
        }
    }
}
