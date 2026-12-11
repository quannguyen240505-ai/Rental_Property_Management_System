# Property pricing recipient lookup (transport foundation)

Baseline: Pricing checkpoint `faad6ce`. This transport and manual worker foundation does not migrate the database, start scheduled jobs, or publish RabbitMQ messages.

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

Enable the corresponding Auth registry entries separately with BCrypt hashes. The caller uses the raw secrets from secret storage. Never put credentials in Git, logs, or payloads. No User JWT or X-Service-Key fallback. Existing user introspection is unchanged. TLS is required for non-loopback URLs. Redirects are rejected. Connect timeout 3s, per-request total timeout 5s, response caps 64 KiB for token/owner and 1 MiB for tenant list. Cache is independent per fixed identity; renew 30 seconds early, never cache short TTLs. A 401 invalidates only the rejected token and retries the identical GET once. No immediate retry on 403. The manual worker honors the existing lease and retry budget.

## Manual recipient worker (default off)

`PROPERTY_NOTIFICATION_RECIPIENTS_WORKER_ENABLED=true` together with `PROPERTY_NOTIFICATION_RECIPIENTS_ENABLED=true` registers an idle `PricingRecipientWorker` bean. Neither flag starts execution. There is no public HTTP endpoint, startup runner or scheduled task. Call `resolveOne()` only outside a transaction; it claims a single intent, looks up distinct primary tenant Auth user IDs in Rental for the claim property and effective date, and persists the snapshot using the existing fenced transaction. This follows the existing tenant notification contract; owner lookup remains a separate capability and is not called or added to the snapshot by this worker.

A valid empty tenant list resolves with zero deliveries. Transport/Auth errors record LOOKUP_ERROR; malformed tenant data records INVALID_RESPONSE. Both use the existing bounded retry policy. A stale lease cannot overwrite another worker's result. FAILURE_RECORDED means the retry or terminal failure was recorded, not successful delivery. Database exceptions propagate; rollback and lease expiry permit recovery. Interrupted lookup preserves the interrupt and leaves the lease to expire. No RabbitMQ publication is performed here.

Scheduler wiring, inbound Room Lookup integration, real Auth/Rental lookup, operational monitoring and live end-to-end validation are separate gates. The snapshot reflects the first successfully committed lookup, not a guarantee of future tenancy. Do not enable this configuration in production before those checks and deployment review.
