package com.rental.auth;

import com.rental.auth.dto.request.*;
import com.rental.auth.dto.response.UserResponse;
import com.rental.auth.entity.TenantRoleGrant;
import com.rental.auth.enums.Role;
import com.rental.auth.enums.UserStatus;
import com.rental.auth.exception.ApiException;
import com.rental.auth.repository.UserRepository;
import com.rental.auth.service.*;
import jakarta.persistence.EntityManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.role-management.verifier.enabled=true",
        "app.role-management.verifier.base-url=http://127.0.0.1:1",
        "server.address=127.0.0.1"
})
@ActiveProfiles("test")
@Import(TenantRolePromotionIntegrationTest.MockRental.class)
class TenantRolePromotionIntegrationTest {
    private static final String PASSWORD = "Customer@12345";
    @Autowired AuthService auth;
    @Autowired UserManagementService management;
    @Autowired TenantRolePromotionService promotion;
    @Autowired TenantRoleVerifier verifier;
    @Autowired TokenIntrospectionService introspection;
    @Autowired UserRepository users;
    @Autowired EntityManager entityManager;
    @LocalServerPort int port;
    @Value("${app.bootstrap.owner.password}") String ownerPassword;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TestConfiguration
    static class MockRental {
        @Bean @Primary
        TenantRoleVerifier mockRentalVerifier() { return mock(TenantRoleVerifier.class); }
    }

    @Test
    void ownerHttpPromotionRevokesOldTokenAndReplayDoesNotMutateAgain() throws Exception {
        var account = register();
        UUID target = account.id(), contract = UUID.randomUUID(), key = UUID.randomUUID();
        long before = users.findById(target).orElseThrow().getTokenVersion();
        String customerToken = auth.login(new LoginRequest(account.username(), PASSWORD)).accessToken();
        String ownerToken = auth.login(new LoginRequest("owner", ownerPassword)).accessToken();
        when(verifier.verify(target, contract)).thenAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return evidence(target, contract);
        });

        try (HttpClient http = HttpClient.newHttpClient()) {
            assertEquals(403, patch(http, customerToken, target, contract, key, "Promotion").statusCode());
            verify(verifier, never()).verify(target, contract);
            assertEquals(400, patch(http, ownerToken, target, contract, null, "Promotion").statusCode());
            verify(verifier, never()).verify(target, contract);
            var granted = patch(http, ownerToken, target, contract, key, "Promotion");
            assertEquals(200, granted.statusCode());
            assertEquals("TENANT", JSON.readTree(granted.body()).get("role").asString());
            assertFalse(introspection.introspect(customerToken).active());
            assertEquals("TENANT", introspection.introspect(
                    auth.login(new LoginRequest(account.username(), PASSWORD)).accessToken()).role());
            assertEquals(200, patch(http, ownerToken, target, contract, key, "Promotion").statusCode());
            assertEquals(409, patch(http, ownerToken, target, contract, key, "Different reason").statusCode());
            assertEquals(409, patch(http, ownerToken, target, contract, UUID.randomUUID(), "Promotion").statusCode());
        }
        verify(verifier, times(1)).verify(target, contract);
        assertEquals(before + 1, users.findById(target).orElseThrow().getTokenVersion());
        assertEquals(1, management.roleHistory(target).size());
        assertNotNull(entityManager.find(TenantRoleGrant.class, key));
    }

    @Test
    void concurrentAccountLockDuringVerificationPreventsGrant() {
        var account = register();
        UUID target = account.id(), contract = UUID.randomUUID(), key = UUID.randomUUID();
        var owner = owner();
        when(verifier.verify(target, contract)).thenAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            management.setStatus(target, new UserStatusRequest(UserStatus.LOCKED));
            return evidence(target, contract);
        });
        assertEquals(HttpStatus.CONFLICT, assertThrows(ApiException.class, () ->
                promotion.promote(owner.getId(), owner.getTokenVersion(), target,
                        request(contract), key.toString())).getStatus());
        var current = users.findById(target).orElseThrow();
        assertEquals(Role.CUSTOMER, current.getRole());
        assertEquals(UserStatus.LOCKED, current.getStatus());
        assertTrue(management.roleHistory(target).isEmpty());
        assertNull(entityManager.find(TenantRoleGrant.class, key));
    }

    @Test
    void staleOrUnavailableEvidenceDoesNotChangeAccount() {
        var account = register();
        UUID target = account.id(), contract = UUID.randomUUID(), key = UUID.randomUUID();
        var owner = owner();
        long before = users.findById(target).orElseThrow().getTokenVersion();
        when(verifier.verify(target, contract)).thenReturn(new TenantRoleVerifier.Evidence(
                target, contract, UUID.randomUUID(), 1, UUID.randomUUID(), UUID.randomUUID(),
                Instant.now().minusSeconds(60)));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ApiException.class, () ->
                promotion.promote(owner.getId(), owner.getTokenVersion(), target,
                        request(contract), key.toString())).getStatus());
        when(verifier.verify(target, contract)).thenThrow(new ApiException(
                HttpStatus.SERVICE_UNAVAILABLE, "RENTAL_VERIFIER_UNAVAILABLE", "Unavailable"));
        assertThrows(ApiException.class, () -> promotion.promote(owner.getId(), owner.getTokenVersion(),
                target, request(contract), key.toString()));
        assertEquals(Role.CUSTOMER, users.findById(target).orElseThrow().getRole());
        assertEquals(before, users.findById(target).orElseThrow().getTokenVersion());
        assertTrue(management.roleHistory(target).isEmpty());
        assertNull(entityManager.find(TenantRoleGrant.class, key));
    }

    @Test
    void revokedOwnerEpochDuringVerificationCannotGrantRole() {
        var account = register();
        UUID target = account.id(), contract = UUID.randomUUID(), key = UUID.randomUUID();
        var owner = owner();
        when(verifier.verify(target, contract)).thenAnswer(invocation -> {
            auth.logoutAll(owner.getId());
            return evidence(target, contract);
        });
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ApiException.class, () ->
                promotion.promote(owner.getId(), owner.getTokenVersion(), target,
                        request(contract), key.toString())).getStatus());
        assertEquals(Role.CUSTOMER, users.findById(target).orElseThrow().getRole());
        assertTrue(management.roleHistory(target).isEmpty());
        assertNull(entityManager.find(TenantRoleGrant.class, key));
    }

    private HttpResponse<String> patch(HttpClient http, String token, UUID target, UUID contract,
                                      UUID key, String reason) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/users/" + target + "/role"))
                .timeout(java.time.Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json");
        if (key != null) builder.header("Idempotency-Key", key.toString());
        String body = JSON.writeValueAsString(Map.of("role", "TENANT", "reason", reason,
                "contractReference", contract.toString(), "contractStatusConfirmed", false));
        return http.send(builder.method("PATCH", HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private UserResponse register() {
        String username = "tenant_grant_" + UUID.randomUUID().toString().substring(0, 12);
        return auth.register(new RegisterRequest(username, PASSWORD, "Tenant Fixture", username + "@example.com", null));
    }

    private com.rental.auth.entity.AppUser owner() { return users.findByUsernameIgnoreCase("owner").orElseThrow(); }
    private RoleChangeRequest request(UUID contract) {
        return new RoleChangeRequest(Role.TENANT, "Promotion", contract.toString(), true);
    }

    private TenantRoleVerifier.Evidence evidence(UUID target, UUID contract) {
        return new TenantRoleVerifier.Evidence(target, contract, UUID.randomUUID(), 3,
                UUID.randomUUID(), UUID.randomUUID(), Instant.now());
    }
}
