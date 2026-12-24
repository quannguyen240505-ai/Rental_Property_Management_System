# SOA-12B payOS Payment Provider Adapter

## Payment Service environment

| Variable | Value |
| --- | --- |
| `PAYOS_ENABLED` | `false` by default. Explicit `true` allows Spring to load the adapter when all settings are valid. |
| `PAYOS_WEBHOOK_ENABLED` | `false` by default. Explicitly enables the HMAC-authenticated webhook route. |
| `PAYOS_RECONCILIATION_ENABLED` | `false` by default. Explicitly enables the MySQL-backed inquiry worker with a configured adapter. |
| `PAYOS_RECONCILIATION_BATCH_SIZE` | `10` by default, range 1–50 per queue per scheduled run. |
| `PAYOS_RECONCILIATION_INTERVAL_MS` | `30000` by default, fixed delay between scheduled runs. |
| `PAYOS_CLIENT_ID` | `<payos-client-id>` |
| `PAYOS_API_KEY` | `<payos-api-key>` |
| `PAYOS_CHECKSUM_KEY` | `<payos-checksum-key>` |
| `PAYOS_RETURN_URL` | `https://<app-host>/payments/return` |
| `PAYOS_CANCEL_URL` | `https://<app-host>/payments/cancel` |

Inject credentials via environment variables from the deployment secret store. Missing/blank credentials or invalid redirect URLs keep the bean unavailable. The application has no runtime mock fallback. Use only test-classpath Mock Adapters and loopback HTTP fixtures for SOA-12B. TENANT checkout through the service returns 503 for payOS even when the bean loads. Prior idempotent requests retain their saved response. Browser redirects are informational.

## API and persistence

The adapter uses Merchant REST v2 through Java 25 HttpClient, Jackson 3.1.5 managed by Spring Boot 4.1.1, and JDK HMAC-SHA256. payOS's published Maven SDK is `vn.payos:payos-java:2.0.1` and targets Java 8. Its POM uses Jackson 2.20.0 and OkHttp 4.12.0. The official Java SDK page also shows 2.1.0 in a Gradle example. This implementation uses the documented REST contract and signature algorithm directly, so the application adds no SDK or transitive dependencies. The SDK artifact was unavailable in the offline Maven cache and the workspace could not connect to Maven Central.

Payment V6 creates `payos_checkout_mapping` with a MySQL AUTO_INCREMENT order code, a unique foreign key to the Payment UUID, and a unique nullable payment link ID. The adapter restricts order code and amount to positive integers representable exactly by JavaScript. Use a dedicated payOS payment channel per deployment/database. Independent databases using one channel could allocate identical order codes. Preserve the sequence and mappings during database restore or failover.

A committed claim gives exactly one caller permission to send POST for a UUID. An uncertain POST preserves the mapping and PENDING transaction. A repeat uses the saved checkout or a GET by the same order code or known link ID. GET can recover the link ID and status. The documented GET response omits checkout URL and QR, so those details may remain unavailable after a lost POST response. An uncertain claim, including a crash before POST, requires reconciliation. A GET rejection or missing order does not authorize another POST in this release.

The provider uses a fixed HTTPS Merchant origin, a 3-second connect timeout and an 8-second request timeout. It validates the signed response, order, link, amount and currency where supplied. Merchant inquiry is a VND API, and the documented GET schema omits currency. Query evidence reaches SUCCESS only for PAID with exact paid amount and zero remaining. Signed callback data must match a local transaction and be corroborated by inquiry. Callback verification only returns evidence. The bank transfer reference is distinct from the link ID. The service stores QR payload separately for future use and keeps it off the public response.

[Merchant API](https://payos.vn/docs/api/) · [Signature specification](https://payos.vn/docs/tich-hop-webhook/kiem-tra-du-lieu-voi-signature/) · [Webhook sample](https://payos.vn/docs/du-lieu-tra-ve/webhook/) · [Java SDK Maven artifact](https://central.sonatype.com/artifact/vn.payos/payos-java/2.0.1)

## Release gates and FR-20 decision

Quân approved payOS and the FR-20 change from a sandbox requirement to automated Mock Adapter tests, integration tests with Mock Adapter and MySQL, and controlled low-value real E2E in SOA-15. SOA-12B exercises the actual adapter through a loopback HTTP stub using synthetic credentials.

TENANT pays the full current balance. Partial manual payment requires an OWNER-approved agreement, and STAFF cannot authorize it. SOA-13A must establish Billing reservation, expiry and serialization with manual collection before TENANT checkout can be enabled. SOA-13B implements the Payment side of [webhook verification, durable replay protection and inquiry](PAYOS_WEBHOOK_RECONCILIATION.md). Authorized Billing delivery, ledger apply and reservation resolution remain SOA-13C. SOA-15 owns controlled real E2E. Before rollout, verify channel ownership and sequence continuity, define operational handling of uncertain creates, and validate redacted audit, key rotation, and replay with the SOA-13 flow.

## Local verification

Run `mvn -pl payment-service package` for the Payment unit suite, the loopback HTTP tests and the service build. For MySQL IT, set `PAYMENT_IT_DB_URL`, `PAYMENT_IT_DB_USER` and `PAYMENT_IT_DB_PASSWORD` against a fresh local `rental_payment_it_*` schema per class. Run `mvn -pl payment-service -Dtest=<class> test` for `OnlinePaymentMySqlIT`, `PayOSMappingMySqlIT`, `DepositReceiptMySqlIT` and `ContractDepositTopupMySqlIT`. Keep `PAYOS_ENABLED=false` and all payOS credentials unset.
