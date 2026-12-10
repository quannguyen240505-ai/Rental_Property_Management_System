package com.rental.billing.service;

import java.util.UUID;

/** Authorization port for OWNER access to a property. Implementations must fail closed. */
public interface OwnerPropertyAuthorization {
    boolean canManageProperty(UUID ownerUserId, UUID propertyId);
}
