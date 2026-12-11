# SOA-13B payOS webhook and reconciliation

## Webhook contract

`POST /api/payments/provider/payos/webhook` accepts `application/json` up to 256 KiB. Enable it explicitly with `PAYOS_WEBHOOK_ENABLED=true` and a configured payOS adapter. The exact POST route uses payOS HMAC-SHA256 over signed data as its authentication. User bearer tokens are irrelevant to this route. The endpoint rejects duplicate JSON keys, malformed JSON, trailing JSON and invalid signatures. Outer envelope status fields do not authorize a transfer.

| HTTP | Meaning |
| --- | --- |
| 204 | Signed evidence, including a quarantined conflict, has committed, or the request replays the same stored financial fields. The known signed registration sample also commits a nonfinancial probe before 204. |
| 400 | Invalid signature, JSON or required signed fields. |
| 413 | Body limit exceeded, including streamed requests. |
| 415 | Content type is unsupported. |
| 422 | Signed order does not map to a known Payment transaction. |
| 503 | Adapter or durable storage unavailable. Retry delivery. |

Payment validates the signed order code, link, amount, currency, bank reference, transfer time and inner result code. The callback amount is a transfer amount. A partial or excess transfer is retained as evidence, and the worker verifies the actual total independently. Known link and currency mismatches are quarantined. The exact documented registration tuple follows a nonfinancial path even if its order code exists locally. The endpoint does not allocate an order code or Payment UUID. SHA-256 of the received body is stored alongside the minimum financial fields. Raw body, signature, account information and credential values are discarded.

[Webhook contract](https://payos.vn/docs/du-lieu-tra-ve/webhook/) · [Signature specification](https://payos.vn/docs/tich-hop-webhook/kiem-tra-du-lieu-voi-signature/) · [Merchant inquiry](https://payos.vn/docs/api/)

## Persistence and processing

Payment V8 adds four tables without altering prior tables.

| Table | Purpose and identity |
| --- | --- |
| `payment_webhook_inbox` | Unique provider and bank reference within this deployment's payment channel. Probes use a separate dedupe key namespace. A reference with conflicting financial fields creates reconciliation evidence and quarantines the inbox row. |
| `payment_inquiry_jobs` | One durable job per Payment UUID. Covers mapped PENDING/TIMEOUT orders and legacy payOS success with missing delivery evidence. Unmapped or unsupported legacy transactions are routed to review. |
| `payment_verification_outbox` | Version 1 `PaymentSucceeded` event with stable event ID and a unique transaction/type key. |
| `payment_reconciliation_cases` | Open reviews keyed by transaction, reason and observation. Holds the minimum money, status and identifier fields for review. |

The three work tables transition READY → PROCESSING → DONE, with READY for retry and MANUAL when automation cannot continue. Workers use MySQL `FOR UPDATE SKIP LOCKED`, commit a lease before HTTP and fence the result with the lease token. Lease duration is 60 seconds. Expired leases can be reclaimed after crash. There are at most eight attempts, starting with 30-second backoff and doubling up to one hour. A terminal review preserves the last error category. A timeout preserves the Payment state and reservation. Operators must review MANUAL work before requeueing.

Inquiry uses GET by the original order code while link ID is missing, and by link ID once known. There is no checkout POST in reconciliation. Lost checkout URL and QR may remain unavailable even after link recovery. Invoice, property and reservation IDs in the event come from Payment's stored context. Promotion requires a managed reservation and provider-create claim, the matching merchant order and link, VND, a signed PAID inquiry, exact received amount and zero remaining. A known callback also requires its transaction reference and amount to appear in the signed inquiry. Multiple transfers may settle one link. The event includes a single provider reference only when the inquiry establishes one unambiguous reference.

SUCCESS and its outbox event commit together. SUCCESS does not regress on old results. Outbox delivery retries with the same ID. Stage B runs delivery only through a test port. It has no Billing transport and never sets `billingApplied`. SOA-13C must confirm Billing ledger application with an authenticated acknowledgement before marking it applied.

Underpayment, overpayment, inconsistent amounts or references, unknown status and terminal orders with funds are retained for reconciliation. A trusted terminal result with zero funds can record audited release evidence, only for a reservation-managed payment and when no callback or prior SUCCESS contradicts it. SOA-13B neither contacts Billing to release reservations nor issues refunds.

## Release gates

Keep both webhook and inquiry disabled by default. The scheduler requires `PAYOS_RECONCILIATION_ENABLED=true` and an available adapter. Batch size defaults to 10 and accepts 1–50 via `PAYOS_RECONCILIATION_BATCH_SIZE`. Set `PAYOS_RECONCILIATION_INTERVAL_MS` to adjust the default 30-second fixed delay. Provider connect and request timeouts remain 3 and 8 seconds.

Before production, agree with Quân on workload identity and Billing grants, route the webhook through Gateway, verify payOS registration behavior in a controlled rollout, and define retention and operations for manual cases and legacy payments. Complete authenticated dispatch, Billing ledger apply and reservation resolution in SOA-13C. Controlled real E2E belongs to SOA-15. The TENANT payOS checkout gate remains closed.
