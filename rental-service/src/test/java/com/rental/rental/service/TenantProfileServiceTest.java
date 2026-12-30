package com.rental.rental.service;

import com.rental.rental.dto.CreateTenantProfileRequest;
import com.rental.rental.repository.TenantProfileRepository;
import com.rental.rental.security.TenantAccountClient;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TenantProfileServiceTest {
    @ParameterizedTest
    @CsvSource({"1062,tenant_profiles.PRIMARY", "1452,uq_tenant_profiles_user_id"})
    void unrelatedDatabaseErrorsAreNotRetriedAsProfileReuse(int errorCode, String constraintName) {
        var repository = mock(TenantProfileRepository.class);
        var service = new TenantProfileService(repository, mock(TenantAccountClient.class));
        var userId = UUID.randomUUID();
        var request = new CreateTenantProfileRequest(userId, "Fixture", null, null);
        var violation = new ConstraintViolationException(
                "fixture failure", new SQLException("fixture failure", "23000", errorCode), constraintName);
        var failure = new DataIntegrityViolationException("fixture failure", violation);
        when(repository.findByUserId(userId)).thenReturn(Optional.empty());
        when(repository.saveAndFlush(any())).thenThrow(failure);

        assertSame(failure, assertThrows(DataIntegrityViolationException.class,
                () -> service.create(request, "Bearer fixture")));
        verify(repository).findByUserId(userId);
    }
}
