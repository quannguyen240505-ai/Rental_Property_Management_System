# Property pricing recipient lookup (transport foundation)

Baseline: Pricing checkpoint `faad6ce`. This additive change does not migrate the database, resolve outbox intents, schedule jobs, or publish RabbitMQ messages.

| Lookup | Client | Audience | Scope | Endpoint |
| --- | --- | --- | --- | --- |
| Owner | property-owner-lookup | auth-service | auth.owner.read | GET /internal/auth/owner |
| Tenant | property-rental-lookup | rental-service | rental.tenants.read | GET /internal/properties/{propertyId}/tenant-user-ids?asOf=YYYY-MM-DD |

The owner response must contain a canonical `ownerUserId` UUID. A missing or conflicting owner is a lookup failure. The rental response must contain matching `propertyId`, matching ISO `asOf`, and a UUID array `tenantUserIds`. A valid empty array is a successful tenant lookup, not a failed lookup. Null, malformed, or mismatched responses fail closed. Duplicates are removed. The caller must not persist a partial recipient snapshot when an obligatory lookup fails.

Opt-in transport settings (environment variables):

- `PROPERTY_NOTIFICATION_RECIPIENTS_ENABLED=true` (default disabled)
- `PROPERTY_NOTIFICATION_RECIPIENTS_AUTH_BASE_URL` (direct Auth origin)
- `PROPERTY_NOTIFICATION_RECIPIENTS_RENTAL_BASE_URL` (direct Rental origin)
- `WORKLOAD_PROPERTY_OWNER_LOOKUP_CLIENT_SECRET`
- `WORKLOAD_PROPERTY_RENTAL_LOOKUP_CLIENT_SECRET`

Enable the corresponding Auth registry entries separately with BCrypt hashes. The caller uses the raw secrets from secret storage. Never put credentials in Git, logs, or payloads. No User JWT or X-Service-Key fallback. Existing user introspection is unchanged. TLS is required for non-loopback URLs. Redirects are rejected. Connect timeout 3s, per-request total timeout 5s, response caps 64 KiB for token/owner and 1 MiB for tenant list. Cache is independent per fixed identity; renew 30 seconds early, never cache short TTLs. A 401 invalidates only the rejected token and retries the identical GET once. No immediate retry on 403. A future worker must honor the existing lease and retry budget.

The recipient selection policy, snapshot worker, scheduler, integration with the inbound room lookup branch and live Auth/Rental validation remain separate steps. Do not enable this configuration in production before those checks and deployment review.
