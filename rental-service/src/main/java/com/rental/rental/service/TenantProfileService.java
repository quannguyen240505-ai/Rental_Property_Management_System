package com.rental.rental.service;

import com.rental.rental.dto.CreateTenantProfileRequest;
import com.rental.rental.dto.TenantProfileResponse;
import com.rental.rental.entity.TenantProfile;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.repository.TenantProfileRepository;
import com.rental.rental.security.TenantAccountClient;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class TenantProfileService {

    private static final String USER_ID_CONSTRAINT = "uq_tenant_profiles_user_id";
    private final TenantProfileRepository repository;
    private final TenantAccountClient accounts;

    public TenantProfileService(TenantProfileRepository repository, TenantAccountClient accounts) {
        this.repository = repository;
        this.accounts = accounts;
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public CreationResult create(CreateTenantProfileRequest request, String authorization) {
        UUID userId = request.userId();
        if (userId != null) {
            accounts.requireEligible(userId, authorization);
            var existing = repository.findByUserId(userId);
            if (existing.isPresent()) {
                return new CreationResult(toResponse(existing.get()), false);
            }
        }

        TenantProfile tenant = new TenantProfile();
        tenant.setFullName(request.fullName().trim());
        tenant.setPhone(request.phone());
        tenant.setEmail(request.email());
        tenant.setUserId(userId);

        try {
            // The repository owns the write transaction and rolls it back before a retry reads the winner.
            return new CreationResult(toResponse(repository.saveAndFlush(tenant)), true);
        } catch (DataIntegrityViolationException ex) {
            if (userId == null || !isUserIdConflict(ex)) {
                throw ex;
            }
            return repository.findByUserId(userId)
                    .map(existing -> new CreationResult(toResponse(existing), false))
                    .orElseThrow(() -> ex);
        }
    }

    private static boolean isUserIdConflict(DataIntegrityViolationException failure) {
        for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation && violation.getErrorCode() == 1062) {
                String key = violation.getConstraintName();
                return key != null && (key.equals(USER_ID_CONSTRAINT) || key.endsWith("." + USER_ID_CONSTRAINT));
            }
        }
        return false;
    }

    public record CreationResult(TenantProfileResponse profile, boolean created) {}

    @Transactional(readOnly = true)
    public TenantProfileResponse getById(UUID id) {
        TenantProfile tenant = repository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Tenant profile not found"
                ));

        return toResponse(tenant);
    }

    @Transactional(readOnly = true)
    public java.util.List<TenantProfileResponse> list() {
        return repository.findAll(org.springframework.data.domain.Sort.by("fullName")).stream()
                .map(this::toResponse).toList();
    }

    private TenantProfileResponse toResponse(TenantProfile tenant) {
        return new TenantProfileResponse(
                tenant.getId(),
                tenant.getUserId(),
                tenant.getFullName(),
                tenant.getPhone(),
                tenant.getEmail(),
                tenant.getCreatedAt(),
                tenant.getUpdatedAt()
        );
    }
}
