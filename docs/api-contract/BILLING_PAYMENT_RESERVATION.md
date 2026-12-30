# SOA-13A Billing payment reservation

Billing locks the invoice using the same pessimistic write lock as `ManualInvoicePaymentService`. It reads the current tenant, status and outstanding balance inside that transaction. The requested integer VND amount must equal the entire outstanding balance, including for a legacy PARTIALLY_PAID invoice. Billing V7 uniquely indexes the Payment transaction UUID and a generated active invoice key. Reservation records leave the invoice, ledger and due date unchanged.

| State | Active | Transition |
| --- | --- | --- |
| RESERVED | Yes | Billing accepted the immutable request. Prepare can move it to CHECKOUT_STARTED. Release before prepare records NO_PROVIDER_ATTEMPT. Both operations take the invoice lock. |
| CHECKOUT_STARTED | Yes | Billing may have authorized Provider I/O. Prepare can replay. Release requires matching trusted terminal inquiry evidence of zero funds and a durable evidence reference. |
| RELEASED | No | Terminal. A valid release replay returns the existing reservation and preserves its resolution time, reason and evidence. A new checkout uses a new transaction UUID and the current full outstanding balance. |
| REJECTED | No | Terminal record of a business rejection for the original transaction and amount. Reserved amount is zero. A different payload conflicts. Release is denied. |
| APPLIED | No | Verified checkout was applied to the invoice ledger in the same transaction. The reservation stores the event ID as its resolution evidence. Release is denied. |

Release records resolution time and reason. For provider closure, a trusted reconciliation workflow must establish the terminal link state and zero funds for the same transaction before invoking the domain operation. Adapter status CANCELLED alone is insufficient. A timeout, missing response, missing order or elapsed time never releases an active reservation. Rejected and released records cannot be rearmed. An unmatched tenant is rejected without a decision record.

## Internal API contract

These routes describe the Payment-to-Billing contract. SOA-13C.2-B.2 implements the Billing controllers. `WORKLOAD_BILLING_INTERNAL_ENABLED` remains `false` by default; while disabled, the workload chain denies every `/internal/**` request and the user API chain also denies these routes. When enabled, only the configured workload JWT, client identity and operation scope authorize each method. User bearer tokens, role headers and `X-Service-Key` cannot authorize these operations. The shared Auth introspection key authorizes access to introspection only.

| Method and route | Authenticated operation |
| --- | --- |
| PUT /internal/payment-reservations/{paymentTransactionId} | Body: `invoiceId`, `tenantUserId`, positive integer `amount`, `currency=VND`. Transaction UUID comes from the path. Reserve idempotently and return the immutable request and decision. |
| GET /internal/payment-reservations/{paymentTransactionId} | Retrieve the reservation/decision by Payment transaction UUID. |
| POST /internal/payment-reservations/{paymentTransactionId}/prepare | Body: `reservationId`. Authorize the provider create attempt idempotently under the invoice lock. |
| POST /internal/payment-reservations/{paymentTransactionId}/release | Only the `payment-reconciliation` workload with audience `billing-service` and scope `billing.reservations.release` may call this route. Both request forms require `reservationId` and a body `paymentTransactionId` matching the path. See the forms below. |

- Before prepare, send `reason: "NO_PROVIDER_ATTEMPT"` without provider evidence. Billing releases a `RESERVED` reservation under the same invoice lock as prepare. If prepare wins the lock, this release returns `409`. If release wins, prepare returns the existing `RELEASED` result and cannot start checkout.
- After prepare, omit `reason` and send terminal `status` (`CANCELLED`, `EXPIRED`, `FAILED`), explicit `amountReceived: 0`, and a nonblank `evidenceReference` up to 120 characters. The reference identifies durable evidence from a verified inquiry for the same transaction. Billing stores the reference with the release under the invoice lock.
- Both forms return the existing reservation on a valid replay against `RELEASED`. Unknown transactions return `404`, mismatched identities or disallowed states return `409`, and malformed forms return `400`.

`POST /internal/online-payment-applications` accepts the `PaymentSucceeded` v1 evidence object. A semantically rejected event is durably recorded for reconciliation and returns `409`; it never returns an ACK. A successful response contains the `Ack` only after the existing `OnlineInvoicePaymentService` transaction commits. `GET /internal/online-payment-applications/{eventId}` reads that persisted ACK and returns `404` when no applied ACK exists; it never applies ledger entries.

SOA-13C.2-B.3 connects Payment to these six operations with three separate workload clients: `payment-checkout` handles reserve/read/prepare, `payment-reconciliation` handles read/release, and `payment-outbox` handles apply/ACK lookup. Requests use finite timeouts, no redirects, no user JWT or `X-Service-Key` fallback, and retry a `401` at most once with the same body after invalidating only the rejected token. `403` is not retried. `409` apply outcomes are retained for manual reconciliation; transient `503`/transport failures retry through the durable outbox.

Payment accepts an apply acknowledgement only when event ID, payment transaction ID, invoice ID, reservation ID, application ID, applied amount, `VND` currency and `appliedAt` are all present and match the immutable event. A lost apply response is reconciled through the read-only ACK endpoint. Payment writes `billing_applied_at` and marks the outbox `DONE` in one local transaction guarded by the current lease token. A missing or mismatched ACK cannot complete the outbox. `PAYMENT_BILLING_OUTBOX_ENABLED` defaults to `false`; checkout and real payOS remain disabled by their existing default gates. Payment V8 already contains `billing_applied_at`; this transport requires no migration.

For `CHECKOUT_STARTED`, the reconciliation caller releases only after a provider inquiry confirms a terminal `CANCELLED`, `EXPIRED` or `FAILED` state with zero funds for a known checkout order. Timeout, unknown/missing order, partial funds, contradictory callback evidence and non-terminal provider status never release a Billing reservation. The authenticated reconciliation workload sends the matching transaction/reservation IDs, zero amount and durable evidence reference.

Reservation responses include reservationId, invoiceId, paymentTransactionId, tenantUserId, requested amount, reserved amount, currency, status, createdAt, resolvedAt and resolutionReason. Initial business rejection is a durable REJECTED decision. Payload reuse for an existing transaction conflicts. Tenant mismatch is forbidden. A missing invoice/transaction is 404. A transport failure leaves the outcome unknown. Release evidence remains an attestation from the authenticated reconciliation workload; Billing checks the path/body transaction identity, reservation identity, terminal state and zero amount. No route interprets timeout or a missing provider order as zero-funds evidence.

## Recovery and manual collection

Payment V7 identifies rows created by the reservation workflow, stores the Billing reservation UUID and records a conditional provider-create claim. Payment commits its UUID, obtains or replays Billing reserve, saves the link, obtains Billing prepare, then claims the single provider create attempt in MySQL. No transaction spans network I/O. Retry the original idempotency key after a lost reserve or prepare ACK. The same Payment UUID recovers the Billing decision and resumes from persisted state. Legacy rows are returned without resuming provider creation.

If a process dies after claiming create, or the provider response is lost, Payment keeps the transaction and Billing keeps the active reservation. Only reconcile the original provider order. A matching Billing release with verified zero-funds evidence lets a retry of the original key close the local transaction. Provider inquiry may recover link ID and status while checkout URL and QR remain unavailable.

Manual apply replays an existing ledger entry first. A new report blocked by reservation, insufficient outstanding balance, or a non-payable invoice retains amount, method, reference, owner, invoice and reason in `manual_payment_reconciliation`. Reservation ID is included when known. A deferred reference cannot be applied using a fresh key on the same invoice. The owner can check the original request through the existing manual payment lookup and receives a conflict indicating reconciliation. No reduction, automatic refund, or workflow that settles the open case is performed here. The approved partial-payment agreement workflow belongs to SOA-10C/D. Manual apply remains OWNER-only.

SOA-13B provides durable Payment evidence and inbox/outbox. SOA-13C.1 provides Billing ledger application and ACK. SOA-13C.2 owns authorized workload transport and Payment acknowledgement. Keep payOS disabled by default and the TENANT checkout gate closed through these dependencies. Controlled real E2E belongs to SOA-15.
