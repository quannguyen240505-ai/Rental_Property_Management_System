package com.rental.billing.service;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class ManualPaymentOwnerScope {
    private final BusinessOwnerAuthorization authorization;

    public ManualPaymentOwnerScope(BusinessOwnerAuthorization authorization) {
        this.authorization = authorization;
    }

    public void require(String owner, String property) {
        final boolean allowed;
        try {
            UUID.fromString(property); // Property is sourced from the invoice, never from the client.
            allowed = authorization.isBusinessOwner(UUID.fromString(owner));
        } catch (RuntimeException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "OWNER_AUTHORIZATION_UNAVAILABLE");
        }
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "MANUAL_PAYMENT_PROPERTY_FORBIDDEN");
        }
    }
}
