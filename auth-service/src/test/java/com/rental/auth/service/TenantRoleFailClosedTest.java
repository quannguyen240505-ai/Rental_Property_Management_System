package com.rental.auth.service;

import com.rental.auth.dto.request.RoleChangeRequest;
import com.rental.auth.entity.AppUser;
import com.rental.auth.enums.Role;
import com.rental.auth.exception.ApiException;
import com.rental.auth.repository.RoleChangeLogRepository;
import com.rental.auth.repository.UserRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class TenantRoleFailClosedTest {

    @Test
    void ownerConfirmationCannotPromoteCustomerWithoutRentalIntegration() {
        assertBlocked(Role.CUSTOMER, Role.TENANT);
    }

    @Test
    void ownerConfirmationCannotDemoteTenantWithoutRentalIntegration() {
        assertBlocked(Role.TENANT, Role.CUSTOMER);
    }

    @Test
    void manualConfirmationConfigurationCannotRestoreTheOldBypass() {
        assertThrows(IllegalStateException.class, () -> new UserManagementService(
                mock(UserRepository.class), mock(RoleChangeLogRepository.class),
                mock(PasswordEncoder.class), mock(PasswordPolicy.class), new RolePolicy(), true));
    }

    private void assertBlocked(Role current, Role requested) {
        var users = mock(UserRepository.class);
        var logs = mock(RoleChangeLogRepository.class);
        var user = new AppUser("test-user", "test-only-hash", "Test User",
                "test@example.invalid", null, current);
        UUID target = UUID.randomUUID();
        when(users.findById(target)).thenReturn(Optional.of(user));
        var service = new UserManagementService(users, logs, mock(PasswordEncoder.class),
                mock(PasswordPolicy.class), new RolePolicy(), false);
        var request = new RoleChangeRequest(requested, "Test confirmation",
                UUID.randomUUID().toString(), true);

        var error = assertThrows(ApiException.class,
                () -> service.setRole(UUID.randomUUID(), target, request));
        assertThat(error.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(error.getCode()).isEqualTo("RENTAL_INTEGRATION_REQUIRED");
        assertThat(user.getRole()).isEqualTo(current);
        assertThat(user.getTokenVersion()).isZero();
        verifyNoInteractions(logs);
        verify(users).findById(target);
        verifyNoMoreInteractions(users);
    }
}
