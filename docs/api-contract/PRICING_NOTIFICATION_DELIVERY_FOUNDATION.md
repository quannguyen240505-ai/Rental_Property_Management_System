# Pricing notification delivery foundation

- Property V9 creates one durable intent for a financial pricing change; V13 also permits one intent for the first successful publication, with nullable previous policy and optional reason.
- V10 adds resolution lease state and immutable per-recipient delivery rows. Existing intents are pending, not assigned recipients by migration.
- Claim resolution in a short transaction; call Rental outside a database transaction using `occurredAt` from the intent and its Vietnam business date. Require the publication-time response contract in `PROPERTY_PRICING_RECIPIENT_LOOKUP.md`. Only a successful complete response (including `[]`) may call `complete`. Null, malformed or failed responses must not become empty snapshots.
- One committed snapshot per intent; one event ID per distinct primary tenant. All children and snapshot marker commit together. A stale lease cannot write. A successful empty snapshot is terminal for resolution. This is the first successfully **committed** lookup snapshot; a crash before commit may require lookup again.
- Delivery body is encoded once (schema v1, PRICING_POLICY_CHANGED, entityId = policy UUID, occurredAt = V9 UTC timestamp, title/message), never regenerated on retry. Parent `RECIPIENTS_RESOLVED` means snapshot complete, not every delivery published.
- Claim/retry/confirm patterns adapted from Billing PR #35 at 0dec8e4: 60s lease, 8 attempts, 5s exponential backoff capped at 300s, token fencing. PUBLISHED means confirmed and not returned; not proof of consumer processing. At-least-once, not exactly-once.
- Recipient HTTP, workload tokens, publisher and independent outbox dispatch/resolve polls are implemented behind opt-in gates. Publisher uses correlated confirms, mandatory sends and bounded timeouts; consumer retry and DLQ remain independent. Do not enable delivery until the precise recipient contract is available.
- FAILED / RECIPIENTS_FAILED are durable terminal states requiring operator investigation. Preserve the saved event IDs and bodies. Never guess historical recipients; if history cannot be reconstructed, hold the intent for review.
- No OWNER mapping or authorization changes. V13 is additive; never edit historical migrations or apply them to a shared DB for QA.

## Transport wiring (opt-in)

`property.notification.publisher.enabled=true` creates the connection factory, mandatory RabbitTemplate and publisher only. Explicit `host`, `port`, `username`, `password`, `virtual-host` settings are required. Correlated confirms and returns are enabled; connection, handshake and confirm timeout are 5 seconds each (not a hard end-to-end send deadline). The publisher flag alone does not enable scheduled dispatch or recipient lookup. The Notification service owns the exchange/queue declarations. TLS and deployment credentials must be agreed before production use; use local QA only for this wiring.

`PricingRabbitRuntimeIT` is outside ordinary unit and MySQL test naming patterns. Run explicitly with `-Dtest=PricingRabbitRuntimeIT test` on a dedicated empty localhost vhost `thien_pricing_publisher_qa_20261209`. It declares the exchange, verifies a mandatory return with no bindings, then adds a unique QA queue and verifies confirmed retry with the same body/event ID. Only that test queue is deleted. The test verifies transport, not database dispatch or end-to-end consumer persistence.

## Operational investigation and retry exhaustion

Use the existing restricted QA/operations access, without printing notification bodies or credential settings. Read-only queries:

```sql
SELECT status, attempts, last_failure, COUNT(*) AS intents
FROM pricing_change_outbox GROUP BY status, attempts, last_failure;
SELECT status, attempts, last_failure, COUNT(*) AS deliveries
FROM pricing_notification_delivery GROUP BY status, attempts, last_failure;
```

Investigate failed lookup or broker topology, authentication, invalid response, and stale lease causes. Confirm consumer persistence by the stored event ID, in the recipient-scoped QA environment. A `PUBLISHED` row proves broker confirmation only. A failed resolution has no successful snapshot; recover it only after validating the original publication-time scope. A failed delivery already has an event ID and immutable body. Any approved operator recovery must target the original row, coordinate with active workers, and preserve the event ID/body; never create a replacement intent or delivery. Do not change an already-resolved snapshot or attempt reconciliation of old data without explicit approval. No automated replay system is introduced.

## Local end-to-end QA

`PricingNotificationEndToEndIT` is explicitly selected with `-Dtest=PricingNotificationEndToEndIT test` (not part of the normal MySQL IT profile). It requires a single running Notification consumer in the dedicated `thien_pricing_e2e_20261209` localhost vhost and a fresh `notification_thien_e2e_20261209` schema, plus the isolated `rental_property_test_db`. Supply the explicit `qa.notification.datasource.url` (loopback and designated schema), `.username`, and `.password` through approved QA configuration; broker port is supplied by the existing publisher settings so a separate local broker instance can be used. It seeds a V9 intent, snapshots two synthetic tenants, sends a confirmed event without recording PUBLISHED, expires only that QA lease, and uses the real dispatch job to replay and send the other delivery. It reads the Notification database to verify exact recipient, category, content and deduplication. Only its own Property fixture is removed; Notification rows remain as QA evidence. No scheduler or Rental HTTP lookup is exercised; this simulates the lost publication-state window, not a process crash or broker outage.
