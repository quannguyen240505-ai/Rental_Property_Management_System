package com.rental.auth;

import com.rental.auth.dto.request.*;
import com.rental.auth.enums.Role;
import com.rental.auth.enums.UserStatus;
import com.rental.auth.repository.UserRepository;
import com.rental.auth.service.AuthService;
import com.rental.auth.service.TokenIntrospectionService;
import com.rental.auth.service.UserManagementService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class AccountConcurrencyIntegrationTest {
    private static final String PASSWORD = "Customer@12345";
    private static final String NEW_PASSWORD = "NewPassword@12345";

    @Autowired AuthService auth;
    @Autowired UserManagementService management;
    @Autowired UserRepository users;
    @Autowired TokenIntrospectionService introspection;
    @Autowired PlatformTransactionManager transactionManager;

    // Two independent persistence contexts with deterministic interleaving:
    // outer reads, inner commits, outer attempts a stale write.
    private void rejectStaleWrite(UUID id, Runnable winner, Runnable stale) {
        var outer = new TransactionTemplate(transactionManager);
        var inner = new TransactionTemplate(transactionManager);
        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        assertThrows(OptimisticLockingFailureException.class, () ->
                outer.executeWithoutResult(status -> {
                    users.findById(id).orElseThrow();
                    inner.executeWithoutResult(committed -> winner.run());
                    stale.run();
                    users.flush();
                }));
    }

    @Test
    void staleRoleChangeCannotUndoAccountLockOrCommitAudit() {
        var account = register();
        UUID id = account.id();
        UUID owner = ownerId();
        String token = auth.login(new LoginRequest(account.username(), PASSWORD)).accessToken();
        long before = users.findById(id).orElseThrow().getTokenVersion();

        rejectStaleWrite(id,
                () -> management.setStatus(id, new UserStatusRequest(UserStatus.LOCKED)),
                () -> management.setRole(owner, id,
                        new RoleChangeRequest(Role.STAFF, "Stale assignment", null, false)));

        var current = users.findById(id).orElseThrow();
        assertEquals(UserStatus.LOCKED, current.getStatus());
        assertEquals(Role.CUSTOMER, current.getRole());
        assertEquals(before + 1, current.getTokenVersion());
        assertTrue(management.roleHistory(id).isEmpty());
        assertFalse(introspection.introspect(token).active());
    }

    @Test
    void staleProfileEditCannotRestorePreviousRoleOrTokenEpoch() {
        var account = register();
        UUID id = account.id();
        UUID owner = ownerId();
        String token = auth.login(new LoginRequest(account.username(), PASSWORD)).accessToken();
        long before = users.findById(id).orElseThrow().getTokenVersion();

        rejectStaleWrite(id,
                () -> management.setRole(owner, id,
                        new RoleChangeRequest(Role.STAFF, "Employment", null, false)),
                () -> management.updateMe(id, new UpdateProfileRequest("Stale Name", null, null)));

        var current = users.findById(id).orElseThrow();
        assertEquals(Role.STAFF, current.getRole());
        assertEquals("Concurrency Test", current.getFullName());
        assertEquals(before + 1, current.getTokenVersion());
        assertEquals(1, management.roleHistory(id).size());
        assertFalse(introspection.introspect(token).active());
        var fresh = auth.login(new LoginRequest(account.username(), PASSWORD));
        assertEquals("STAFF", introspection.introspect(fresh.accessToken()).role());
    }

    @Test
    void staleLogoutCannotOverwritePasswordRotation() {
        var account = register();
        UUID id = account.id();
        String token = auth.login(new LoginRequest(account.username(), PASSWORD)).accessToken();
        long before = users.findById(id).orElseThrow().getTokenVersion();

        rejectStaleWrite(id,
                () -> auth.changePassword(id, new ChangePasswordRequest(PASSWORD, NEW_PASSWORD)),
                () -> auth.logoutAll(id));

        assertEquals(before + 1, users.findById(id).orElseThrow().getTokenVersion());
        assertFalse(introspection.introspect(token).active());
        assertThrows(com.rental.auth.exception.ApiException.class,
                () -> auth.login(new LoginRequest(account.username(), PASSWORD)));
        assertTrue(introspection.introspect(
                auth.login(new LoginRequest(account.username(), NEW_PASSWORD)).accessToken()).active());
    }

    private com.rental.auth.dto.response.UserResponse register() {
        String username = "concurrent_" + UUID.randomUUID().toString().substring(0, 12);
        return auth.register(new RegisterRequest(username, PASSWORD, "Concurrency Test",
                username + "@example.com", null));
    }

    private UUID ownerId() {
        return users.findByUsernameIgnoreCase("owner").orElseThrow().getId();
    }
}
