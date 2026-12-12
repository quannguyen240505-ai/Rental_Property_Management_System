# Pricing notification delivery foundation

- Property V9 publishes one durable intent only for financial pricing changes.
- V10 adds resolution lease state and immutable per-recipient delivery rows. Existing intents are pending, not assigned recipients by migration.
- Claim resolution in a short transaction; call Rental outside a database transaction using the agreed `asOf = effectiveFrom` contract. Only a successful complete response (including `[]`) may call `complete`. Null, malformed or failed responses must not become empty snapshots.
- One committed snapshot per intent; one event ID per distinct primary tenant. All children and snapshot marker commit together. A stale lease cannot write. A successful empty snapshot is terminal for resolution. This is the first successfully **committed** lookup snapshot; a crash before commit may require lookup again.
- Delivery body is encoded once (schema v1, PRICING_POLICY_CHANGED, entityId = policy UUID, occurredAt = V9 UTC timestamp, title/message), never regenerated on retry. Parent `RECIPIENTS_RESOLVED` means snapshot complete, not every delivery published.
- Claim/retry/confirm patterns adapted from Billing PR #35 at 0dec8e4: 60s lease, 8 attempts, 5s exponential backoff capped at 300s, token fencing. PUBLISHED means confirmed and not returned; not proof of consumer processing. At-least-once, not exactly-once.
- No endpoint, Rental client, service JWT, scheduler, or publishing configuration is wired by this change. The publisher is a plain class; future configuration MUST enable correlated confirms, publisher returns and mandatory sends, bound network timeouts, and remain opt-in. No application automatically sends events from these rows.
- FAILED / RECIPIENTS_FAILED require an explicit operator recovery policy (not implemented here). Do not regenerate existing delivery event IDs. No historical recipients inferred. Snapshot reflects Rental status at lookup time, not a historical reconstruction or future tenant guarantee.
- No OWNER mapping or authorization changes. V10 is local until migration coordination; never edit V1-V9 or apply to shared DB for QA.

## Transport wiring (opt-in)

`property.notification.publisher.enabled=true` creates the connection factory, mandatory RabbitTemplate and publisher only. Explicit `host`, `port`, `username`, `password`, `virtual-host` settings are required. Correlated confirms and returns are enabled; connection, handshake and confirm timeout are 5 seconds each (not a hard end-to-end send deadline). No dispatch bean, scheduler, exchange declaration or recipient HTTP client is enabled by the application. TLS and deployment credentials must be agreed before production use; use local QA only for this wiring.

`PricingRabbitRuntimeIT` is outside ordinary unit and MySQL test naming patterns. Run explicitly with `-Dtest=PricingRabbitRuntimeIT test` on a dedicated empty localhost vhost `thien_pricing_publisher_qa_20261209`. It declares the exchange, verifies a mandatory return with no bindings, then adds a unique QA queue and verifies confirmed retry with the same body/event ID. Only that test queue is deleted. The test verifies transport, not database dispatch or end-to-end consumer persistence.

## Local end-to-end QA

`PricingNotificationEndToEndIT` is explicitly selected with `-Dtest=PricingNotificationEndToEndIT test` (not part of the normal MySQL IT profile). It requires a single running Notification consumer in the dedicated `thien_pricing_e2e_20261209` localhost vhost and a fresh `notification_thien_e2e_20261209` schema, plus the existing isolated `rental_property_test_db`. It seeds a V9 intent, snapshots two synthetic tenants, sends a confirmed event without recording PUBLISHED, expires only that QA lease, and uses the real dispatch job to replay and send the other delivery. It reads the Notification database to verify exact recipient, category, content and deduplication. Only its own Property fixture is removed; Notification rows remain as QA evidence. No scheduler or Rental HTTP lookup is exercised; this simulates the lost publication-state window, not a process crash or broker outage.
