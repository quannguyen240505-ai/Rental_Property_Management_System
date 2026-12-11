# Property pricing recipient lookup (transport foundation)

Baseline: Pricing checkpoint `faad6ce`. The transport, worker and opt-in scheduler do not require a database migration. Scheduled jobs are disabled by default.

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

`PROPERTY_NOTIFICATION_RECIPIENTS_WORKER_ENABLED=true` together with `PROPERTY_NOTIFICATION_RECIPIENTS_ENABLED=true` registers an idle `PricingRecipientWorker` bean. Neither flag alone starts execution. There is no public HTTP endpoint or startup runner. Call `resolveOne()` only outside a transaction; it claims a single intent, looks up distinct primary tenant Auth user IDs in Rental for the claim property and effective date, and persists the snapshot using the existing fenced transaction. This follows the existing tenant notification contract; owner lookup remains a separate capability and is not called or added to the snapshot by this worker.

A valid empty tenant list resolves with zero deliveries. Transport/Auth errors record LOOKUP_ERROR; malformed tenant data records INVALID_RESPONSE. Both use the existing bounded retry policy. A stale lease cannot overwrite another worker's result. FAILURE_RECORDED means the retry or terminal failure was recorded, not successful delivery. Database exceptions propagate; rollback and lease expiry permit recovery. Interrupted lookup preserves the interrupt and leaves the lease to expire. No RabbitMQ publication is performed here.

Inbound Room Lookup integration, real Auth/Rental lookup, operational monitoring and live end-to-end validation remain separate gates. The snapshot reflects the first successfully committed lookup, not a guarantee of future tenancy. Do not enable this configuration in production before those checks and deployment review.

## Scheduled outbox processing (default off)

Set `PROPERTY_NOTIFICATION_SCHEDULER_ENABLED=true` only in an explicitly approved environment. The recipient transport and worker flags above and `PROPERTY_NOTIFICATION_PUBLISHER_ENABLED=true` (with explicit host, port, username, password and virtual-host settings) must also be enabled. Missing worker or publisher dependencies fail application startup. The publisher and worker are idle without scheduler activation.

A dedicated two-thread scheduler runs independent recipient and dispatch polls, each initially delayed 5 seconds and with a 5-second fixed delay after completion. Each poll attempts at most five items and stops early when no work is available. Same-stage overlapping invocations are skipped within one JVM; different instances coordinate via the existing database claims and lease tokens. No outer transaction is held across HTTP or RabbitMQ. An unexpected runtime exception stops that batch, logs only a sanitized stage warning and allows subsequent polling; lease recovery and durable retry state remain authoritative. Interruption stops further attempts; shutdown cancels scheduled work and waits up to 10 seconds for scheduler termination. No change to the recipient policy, event identity, retry budgets or migrations.

Before enabling, verify the dedicated QA database, broker topology and credentials, actual Auth/Rental integration, and operational visibility of failed intents/deliveries. Scheduler timing is not a guarantee of delivery latency. A successful poll or broker confirmation is not proof of consumer persistence.
