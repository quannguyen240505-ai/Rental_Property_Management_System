package com.rental.auth.controller;

import com.rental.auth.dto.response.CustomerDisplayName;
import com.rental.auth.enums.Role;
import com.rental.auth.repository.UserRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;
import java.util.UUID;

@RestController
public class InternalCustomerNamesController {
    public static final String PATH = "/internal/auth/customer-display-names";
    private final UserRepository users;

    InternalCustomerNamesController(UserRepository users) {
        this.users = users;
    }

    record NameRequest(@NotEmpty @Size(max = 100) List<@NotNull UUID> ids) {}

    @PostMapping(PATH)
    List<CustomerDisplayName> names(@Valid @RequestBody NameRequest request) {
        return users.findCustomerDisplayNames(Set.copyOf(request.ids()), Set.of(Role.CUSTOMER, Role.TENANT));
    }
}
