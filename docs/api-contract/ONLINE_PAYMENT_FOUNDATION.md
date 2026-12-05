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

PaymentProvider is injected through Spring. Its contract separates checkout, authenticated callback validation and inquiry. The immutable Payment UUID maps to the provider merchant reference used for deduplication and inquiry. Only an HTTPS checkout URL without user info may be exposed. SOA-12B adds a disabled-by-default payOS adapter. Synthetic implementations live on the test classpath.

## HTTP contract proposed for approval

Reuse the existing transaction route family. Gateway already forwards /api/payments/** to Payment. Direct services carry current SOA-10/11 Billing scope.

| Method and path | Contract |
|---|---|
| POST /api/payments/transactions | TENANT only. UUID Idempotency-Key and body containing invoiceId and integer VND amount. Returns 202 with id, invoiceId, amount, currency, provider, status, checkoutUrl, nullable qrPayload and billingApplied. |
| GET /api/payments/transactions/{id} | TENANT reads a managed transaction belonging to their principal. Unknown, legacy and foreign ids return 404. Replies use Cache-Control no-store. |
| POST /api/payments/provider/payos/webhook | Disabled by default. HMAC-authenticated callback returns 204 after inbox commit. Browser redirects are informational. |
| GET /api/payments/me | Deferred until transaction history and pagination policy are agreed. |

Payment forwards the caller's bearer to GET /api/invoices/{id} to check tenant, property, status and amount. Billing rechecks the entire current VND balance under the invoice lock when reserving. A reused key is scoped to the original tenant, invoice and amount. A conflicting payload returns 409. A retry recovers the same Payment UUID and Billing reservation. Availability failures return 503 before provider create. PayOS checkout for TENANT remains disabled in SOA-13A.

## State and reconciliation

Only PENDING creation is enabled in SOA-12A. The intention for subsequent phases is PENDING to SUCCESS, FAILED or CANCELLED only from authenticated, identity- and amount-matched evidence. Transport uncertainty preserves PENDING. Historical TIMEOUT remains readable in the database and reserves the invoice until reconciled. SUCCESS is independent of billingApplied. Duplicate or old evidence must not downgrade a verified SUCCESS. When verified success follows a prior terminal result, retain evidence and reconcile against provider inquiry instead of allowing arrival order to decide the outcome.

SOA-13A adds [Billing reservation and concurrency control](BILLING_PAYMENT_RESERVATION.md). Billing and OWNER manual ledger apply use the same invoice lock. Payment commits its transaction and reservation link before obtaining Billing prepare and claiming provider create. Transport uncertainty preserves the reservation. Conflicting manual evidence is retained for reconciliation. Internal reservation transport is locked pending Payment workload authentication.

SOA-13B implements [signed webhook, durable inbox/outbox and inquiry](PAYOS_WEBHOOK_RECONCILIATION.md). Payment commits verified SUCCESS and one versioned PaymentSucceeded event in the same transaction. Delivery remains unwired. Billing application and authenticated acknowledgements are SOA-13C, which must reuse the invoice lock and payment_applications idempotency. Record billingApplied only after authenticated Billing application acknowledgement.

## Frontend and release decisions

Both checkout responses may include qrPayload from the validated payOS checkout mapping for the authenticated TENANT. Payment requires a PENDING transaction, a matching active Billing checkout reservation and no open reconciliation case. When evidence is missing or the reservation cannot be confirmed, qrPayload is null. Angular currently uses the HTTPS checkout link while a local QR renderer is unavailable. Browser return or query parameters never mark an invoice PAID.

Quân approved payOS and the FR-20 change from a sandbox requirement to Mock Adapter for automated tests, Mock Adapter with real MySQL for integration, and controlled low-value real E2E in SOA-15. SOA-12B adds Payment V6, signed payOS checkout and inquiry, and callback verification. The Payment UUID remains the internal identifier. A persistent numeric order code and create claim prevent duplicate POSTs. Link ID, checkout URL and QR payload are retained separately. The provider result is evidence for later reconciliation. SOA-13 owns the public webhook, deduplication and Billing application. SOA-13A owns Billing reservation and serialization with manual collection. See [payOS configuration and release gates](PAYOS_CONFIGURATION.md).
