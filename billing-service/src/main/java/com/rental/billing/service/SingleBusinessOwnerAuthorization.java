package com.rental.billing.service;

import java.util.UUID;
import org.springframework.stereotype.Component;

/** OWNER is a global business role. The Auth-backed principal is validated before this port is called. */
@Component
public class SingleBusinessOwnerAuthorization implements BusinessOwnerAuthorization {
    @Override
    public boolean isBusinessOwner(UUID ownerUserId) {
        // AuthTokenIntrospector verifies token activity; BillingAccess.owner verifies
        // the UUID principal and current OWNER authority before this authorization port.
        return ownerUserId != null;
    }
}
