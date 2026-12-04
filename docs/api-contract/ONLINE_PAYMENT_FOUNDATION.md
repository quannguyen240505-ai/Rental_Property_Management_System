# SOA-12A online payment foundation

## Service boundaries

| Component | Responsibility |
|---|---|
| Payment deposit flows | Own hold receipts, contract top-ups, CUSTOMER confirmation and STAFF cash handover. Existing receipt and audit tables remain independent of invoice checkout. |
| Billing manual payment | OWNER confirms CASH or BANK_TRANSFER. Billing locks the invoice and updates its own ledger and balance in one transaction. |
| Payment online | Authenticate TENANT through Auth, verify the invoice through Billing, reserve a transaction, call the injected provider adapter and retain provider evidence for future reconciliation. |
| Billing online application (SOA-13) | Authenticate the producer, lock the invoice, validate the amount, and apply a verified Payment transaction exactly once. |
| Provider (SOA-12B) | Host checkout, send authenticated notifications and expose a transaction inquiry API. |

Payment V1 already defines payment_transactions and payment_callback_logs. Payment V5 extends the existing transaction table with checkout metadata, verified_at, billing_applied_at and nullable generated active_invoice_id. A new unique index on tenant_user_id plus idempotency_key scopes retries. Provider references are unique per provider. The active invoice index serializes unresolved new checkout attempts. Migration leaves legacy rows unmanaged and preserves their status, ids and history. Unresolved legacy transactions also block a new checkout for their invoice until reconciled.

PaymentProvider is injected through Spring. Its contract separates checkout, authenticated callback validation and inquiry. The immutable Payment UUID is the merchant reference and must be used for provider deduplication and inquiry. Only an HTTPS checkout URL without user info may be exposed. There is no runtime implementation shipped in SOA-12A. Synthetic implementations live on the test classpath.

## HTTP contract proposed for approval

Reuse the existing transaction route family. Gateway already forwards /api/payments/** to Payment. Direct services carry current SOA-10/11 Billing scope.

| Method and path | Contract |
|---|---|
| POST /api/payments/transactions | TENANT only. UUID Idempotency-Key and body containing invoiceId and integer VND amount. Returns 202 with id, invoiceId, amount, currency, provider, status, checkoutUrl and billingApplied. |
| GET /api/payments/transactions/{id} | TENANT reads a managed transaction belonging to their principal. Unknown, legacy and foreign ids return 404. Replies use Cache-Control no-store. |
| POST /api/payments/provider/callback | Proposed for SOA-12B. Route remains denied in SOA-12A. No browser success endpoint. |
| GET /api/payments/me | Deferred until transaction history and pagination policy are agreed. |

Payment forwards the caller's bearer to existing GET /api/invoices/{id}; validates returned id, tenant, property, state and positive balance. It never accepts tenant or property identity from the client. The foundation only accepts the full current balance; partial online payment is pending approval. A reused key succeeds only for the original principal, invoice and amount. A different payload returns 409. Unavailable Auth/Billing return 503 before reservation. Without an adapter checkout returns 503. Unresolved checkout on the invoice returns 409 for a different key. A retry of a saved transaction returns it even when the balance or adapter changed, without contacting the provider again. Poll the saved transaction if checkoutUrl is null. A null URL may mean the provider accepted the request but Payment could not persist the response.

## State and reconciliation

Only PENDING creation is enabled in SOA-12A. The intention for subsequent phases is PENDING to SUCCESS, FAILED or CANCELLED only from authenticated, identity- and amount-matched evidence. Transport uncertainty preserves PENDING. Historical TIMEOUT remains readable in the database and reserves the invoice until reconciled. SUCCESS is independent of billingApplied. Duplicate or old evidence must not downgrade a verified SUCCESS. When verified success follows a prior terminal result, retain evidence and reconcile against provider inquiry instead of allowing arrival order to decide the outcome.

The winning insert commits before provider I/O. Conditional metadata update follows the call. There is no long-held MySQL lock across the provider boundary. Concurrent different keys on one invoice conflict at its active index. This reservation is in Payment only. An OWNER manual payment can still change the balance. The group must choose between a Billing reservation with expiry and reconciliation, or allowing concurrent collection and sending excess verified funds to manual reconciliation. If the balance is insufficient, keep verified SUCCESS with billingApplied=false and a durable reconciliation reason. Do not reduce debt by an adjusted amount, drop the result or refund automatically. On timeout, query by merchant reference before deciding whether checkout may be resumed. Do not blindly resubmit.

SOA-13 proposal: atomically store verified SUCCESS and an outbox record. Publish PaymentSucceeded {transactionId, invoiceId, amount} with eventId, schema version and authenticated transport. Billing reuses the invoice lock and payment_applications unique(payment_transaction_id), source_type PAYMENT_SERVICE, and a namespaced ledger idempotency key. On replay verify previous invoice/amount, return its result, and change no totals. Retry transient failures with backoff; preserve a failing delivery and manual reconciliation after exhaustion. Record billingApplied only after Billing acknowledgement. The Notification consumer already recognizes PAYMENT_SUCCEEDED, but the producer and payload are deferred. Notify after confirmed Billing application if the message claims debt reduction.

## Frontend and release decisions

The Angular Billing service has typed create/status calls for the proposed contract. Existing TENANT invoices, history, debt and OWNER manual payment renderings are unchanged. A later UI can show redirect when a verified adapter provides checkoutUrl and show separate provider and Billing application states. Browser return or query parameters never mark an invoice PAID.

Before SOA-12B approve route names and error contract, full vs partial online amounts, reservation and expiry, handling of concurrent manual collection, overpayment/refund authority, merchant-reference deduplication, and handling of unknown or out-of-order provider results. Implement a real adapter, verify raw callback bytes and signature/key rotation, validate merchant and transaction ID/currency/amount, agree on redacted callback audit and replay limits, and exercise actual sandbox checkout, return, callback, inquiry and timeout through Gateway. FR-20 remains incomplete until real sandbox verification and Billing application are demonstrated.
