package com.rental.billing.service;

import java.util.UUID;

/** Authorization port for the single global business OWNER. Implementations must fail closed. */
public interface BusinessOwnerAuthorization {
    boolean isBusinessOwner(UUID ownerUserId);
}
