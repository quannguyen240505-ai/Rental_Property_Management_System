package com.rental.auth.service;

import java.util.UUID;

import com.rental.auth.entity.AppUser;
import com.rental.auth.enums.Role;
import com.rental.auth.enums.UserStatus;
import com.rental.auth.exception.ApiException;
import com.rental.auth.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OwnerLookupService {
    private final UserRepository users;

    public OwnerLookupService(UserRepository users) {
        this.users = users;
    }

    @Transactional(readOnly = true)
    public UUID activeOwnerId() {
        var activeOwners = users.findAllByRole(Role.OWNER).stream()
                .filter(owner -> owner.getStatus() == UserStatus.ACTIVE)
                .limit(2)
                .map(AppUser::getId)
                .toList();
        if (activeOwners.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "OWNER_NOT_FOUND", "No active OWNER account");
        }
        if (activeOwners.size() > 1) {
            throw new ApiException(HttpStatus.CONFLICT, "OWNER_DATA_CONFLICT", "Multiple active OWNER accounts");
        }
        return activeOwners.getFirst();
    }
}
