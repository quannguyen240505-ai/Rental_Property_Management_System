package com.rental.billing.service;

import java.util.UUID;
import org.springframework.stereotype.Component;

/** Production default until Billing has an authoritative OWNER-to-property source. */
@Component
public class DenyAllOwnerPropertyAuthorization implements OwnerPropertyAuthorization {
    @Override
    public boolean canManageProperty(UUID ownerUserId, UUID propertyId) {
        return false;
    }
}
