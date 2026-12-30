# Property pricing recipient lookup — publication-time contract

Property Phase 2 based on `2de6baa`. Scheduled jobs are disabled by default. The publication-time extension below requires coordinated implementation in Rental; BE #39/#44 currently implement the older date-only contract.

| Lookup | Client | Audience | Scope | Endpoint |
| --- | --- | --- | --- | --- |
| Owner | property-owner-lookup | auth-service | auth.owner.read | GET /internal/auth/owner |
| Tenant | property-rental-lookup | rental-service | rental.tenants.read | GET /internal/properties/{propertyId}/tenant-user-ids?asOf=YYYY-MM-DD&occurredAt=<UTC ISO instant> |

The owner response must contain a canonical `ownerUserId` UUID. A missing or conflicting owner is a lookup failure. For pricing publication, the Rental response must contain matching `propertyId`, matching ISO `asOf`, matching UTC `occurredAt`, and a UUID array `tenantUserIds`. A response with only the old date fields is rejected. The request instant is read from the durable pricing intent and `asOf` is derived from that instant in `Asia/Ho_Chi_Minh`. Neither the effective date nor the lookup/retry clock is used. A valid empty array is a successful tenant lookup, not a failed lookup. Null, malformed, or mismatched responses fail closed. Duplicates are removed. The caller must not persist a partial recipient snapshot when an obligatory lookup fails.

Opt-in transport settings (environment variables):

- `PROPERTY_NOTIFICATION_RECIPIENTS_ENABLED=true` (default disabled)
- `PROPERTY_NOTIFICATION_RECIPIENTS_AUTH_BASE_URL` (direct Auth origin)
- `PROPERTY_NOTIFICATION_RECIPIENTS_RENTAL_BASE_URL` (direct Rental origin)
- `WORKLOAD_PROPERTY_OWNER_LOOKUP_CLIENT_SECRET`
- `WORKLOAD_PROPERTY_RENTAL_LOOKUP_CLIENT_SECRET`

Enable the corresponding Auth registry entries separately with BCrypt hashes. The caller uses the raw secrets from secret storage. Never put credentials in Git, logs, or payloads. No User JWT or X-Service-Key fallback. Existing user introspection is unchanged. TLS is required for non-loopback URLs. Redirects are rejected. Connect timeout 3s, per-request total timeout 5s, response caps 64 KiB for token/owner and 1 MiB for tenant list. Cache is independent per fixed identity; renew 30 seconds early, never cache short TTLs. A 401 invalidates only the rejected token and retries the identical GET once. No immediate retry on 403. The manual worker honors the existing lease and retry budget.

## Rental integration extension (pending Sáng)

Keep the existing path, OAuth client, scope and date-only behavior for other authorized callers. Add the `occurredAt` query field for the pricing caller and the matching response field. Example (illustrative IDs omitted): `asOf=2026-12-18&occurredAt=2026-12-18T16:59:59.123456Z`.

- Validate that `asOf` equals the Vietnam business date of `occurredAt`. Resolve actual occupancy for the affected property at that instant, respecting contract linkage and applicable pricing scope. Deduplicate the primary tenant Auth user UUID.
- Exclude future/not-yet-occupied, cancelled, already ended, and already handed-over contracts, including ACTIVE contracts awaiting finance completion. Occupancy and checkout history must be evaluated at the supplied instant; a current status cannot stand in for historical status. If the evidence is insufficient, return a non-200 response, e.g. 409/503, instead of an empty or guessed set.
- Only echo `occurredAt` when this precise lookup has been implemented and successfully completed. Echoing the field with the old query is insufficient. An old server response is rejected by Property and the intent remains retryable within its existing budget.
- Retries use the same instant and date; no additional notification is scheduled for the effective date. New tenants receive pricing disclosure during contract confirmation (see `PROPERTY_RENTAL_CONTRACT_PRICING_DISCLOSURE.md`).

Until #39/#44 implement and verify this extension, keep the pricing scheduler disabled in joint deployment. No Rental source or existing date-only caller was changed in this checkpoint.

## Manual recipient worker (default off)

`PROPERTY_NOTIFICATION_RECIPIENTS_WORKER_ENABLED=true` together with `PROPERTY_NOTIFICATION_RECIPIENTS_ENABLED=true` registers an idle `PricingRecipientWorker` bean. Neither flag alone starts execution. There is no public HTTP endpoint or startup runner. Call `resolveOne()` only outside a transaction; it claims a single intent, looks up distinct primary tenant Auth user IDs in Rental for the claim property at the original publication instant, and persists the snapshot using the existing fenced transaction. The response must satisfy the publication-time contract; owner lookup remains a separate capability and is not called or added to the snapshot by this worker.

A valid empty tenant list resolves with zero deliveries. Transport/Auth errors record LOOKUP_ERROR; malformed tenant data records INVALID_RESPONSE. Both use the existing bounded retry policy. A stale lease cannot overwrite another worker's result. FAILURE_RECORDED means the retry or terminal failure was recorded, not successful delivery. Database exceptions propagate; rollback and lease expiry permit recovery. Interrupted lookup preserves the interrupt and leaves the lease to expire. No RabbitMQ publication is performed here.

Inbound Room Lookup integration, real Auth/Rental lookup, operational monitoring and live end-to-end validation remain separate gates. The first successfully committed snapshot must reflect tenancy at the original publication instant. Existing already-resolved snapshots and delivery identities are preserved. Do not enable this configuration in production before those checks and deployment review.

## Scheduled outbox processing (default off)

Set `PROPERTY_NOTIFICATION_SCHEDULER_ENABLED=true` only in an explicitly approved environment. The recipient transport and worker flags above and `PROPERTY_NOTIFICATION_PUBLISHER_ENABLED=true` (with explicit host, port, username, password and virtual-host settings) must also be enabled. Missing worker or publisher dependencies fail application startup. The publisher and worker are idle without scheduler activation.

A dedicated two-thread scheduler runs independent recipient and dispatch polls, each initially delayed 5 seconds and with a 5-second fixed delay after completion. Each poll attempts at most five items and stops early when no work is available. Same-stage overlapping invocations are skipped within one JVM; different instances coordinate via the existing database claims and lease tokens. No outer transaction is held across HTTP or RabbitMQ. An unexpected runtime exception stops that batch, logs only a sanitized stage warning and allows subsequent polling; lease recovery and durable retry state remain authoritative. Interruption stops further attempts; shutdown cancels scheduled work and waits up to 10 seconds for scheduler termination. The scheduler continues to process available work and retries after commit; it never waits for `effectiveFrom`. Event identity and retry budgets are unchanged.

Before enabling, verify the dedicated QA database, broker topology and credentials, actual Auth/Rental integration, and operational visibility of failed intents/deliveries. Scheduler timing is not a guarantee of delivery latency. A successful poll or broker confirmation is not proof of consumer persistence.
