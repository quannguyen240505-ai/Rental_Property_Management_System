# SOA-11A invoice lifecycle

## Cancellation and due date

OWNER can call POST /api/invoices/{id}/cancel with {"reason":"Incorrect draft"}. The reason is nonblank and limited to 500 characters. A successful request returns the invoice with cancelledBy, cancelledAt (UTC), and cancellationReason. Only an unpaid, never-issued DRAFT without ledger entries can be cancelled. An identical retry by the same OWNER returns the stored cancellation. A different reason or actor, or a non-cancellable state, returns 409. Issue, cancel and manual payment lock the same invoice row.

Billing V4 adds three nullable cancellation columns. Cancellation preserves the invoice and lines, presents zero outstanding, and excludes that draft from tenant views and debt.

## Replacing a cancelled draft

OWNER uses `POST /api/invoices` with the normal draft payload and `"replacesInvoiceId": "<cancelled invoice UUID>"`. An initial draft has no predecessor. When a contract and billing period already have history, creation requires the UUID of the cancelled predecessor that has no successor. The predecessor must belong to the same contract and `billingPeriod`, have been cancelled before issue and have no payments. Rental contract verification still applies to the new draft.

Success returns 201 with a new UUID and `replacesInvoiceId`. OWNER can list the contract/period history and retrieve individual records. STAFF keeps existing read scope and cannot create, cancel or issue via this workflow. TENANT sees the replacement after issue and cannot access its unpublished predecessor. The new draft starts with zero paid amount, no issue date, no payment deadline, and no ledger or extension records. Lines come from the new draft payload. Historical cancellation metadata remains read-only.

An unknown predecessor returns 404. A predecessor from a different contract/period returns 400 (`REPLACEMENT_SOURCE_MISMATCH`). An ineligible or already replaced predecessor, a missing predecessor for a period with history, or an existing non-cancelled invoice for the period returns 409. A concurrent conflict can be resolved by listing the period again. Each cancelled replacement can become the predecessor of the next draft.

Billing V6 adds a self-reference and a unique predecessor key. The generated `active_billing_period` equals `billing_period` for non-cancelled invoices and is null for cancelled invoices. MySQL enforces one non-cancelled invoice through `(contract_id, active_billing_period)`. The migration checks existing data before replacing the old key and leaves the original rows intact. A future switch to the Rental cycle can replace the generated key's period source with `period_number`; the replacement chain is still keyed by invoice UUID.

Since SOA-11D.1, POST /api/invoices does not require dueDate. Billing ignores that field if a legacy client sends it. A DRAFT response has null issueDate and dueDate. POST /api/invoices/{id}/issue stores the issue date in Asia/Ho_Chi_Minh and the due date five calendar days later in the same transaction. A repeated issue returns 409 and preserves both dates.

Billing projects OVERDUE for ISSUED or PARTIALLY_PAID invoices with positive balance starting the day after the due date in Asia/Ho_Chi_Minh. The due date itself is still on time. A partial payment leaves the effective status OVERDUE while a balance remains. Full payment returns PAID. Reads leave the balance and ledger intact, and Billing adds no penalty or interest.

Billing V4 already allows null due_date. Billing V5 copies the stored deadline of historical issued invoices to original_due_date and clears legacy pre-issue draft deadlines. At issue time Billing writes both originalDueDate and dueDate using the five-day rule. The invoice API exposes originalDueDate as the original deadline and dueDate as the effective deadline. Drafts return null for both.

## Payment extensions

All paths below are relative to `/api/invoices/{invoiceId}/payment-extensions`.

| Method and suffix | Actor | Body | Success |
|---|---|---|---|
| POST | TENANT with own outstanding invoice | `{"reason":"Waiting for salary","requestedDueDate":"YYYY-MM-DD"}` | 201, new PENDING request |
| GET | Scoped OWNER or TENANT with own published invoice | — | 200, newest-first request history |
| GET `/details` | Scoped OWNER or TENANT with own published invoice | — | 200, history and current deadline limits |
| POST `/{requestId}/approve` | Scoped OWNER | `{"reviewReason":"Approved after review"}` | 200, approved request |
| POST `/{requestId}/reject` | Scoped OWNER | `{"reviewReason":"Insufficient information"}` | 200, rejected request |

Request and review reasons are required and limited to 500 characters. Dates use Asia/Ho_Chi_Minh. The proposed deadline must follow the effective deadline and be today or later. Each history row returns id, invoiceId, tenantUserId, reason, requestedDueDate, dueDateBeforeRequest, status, createdAt, reviewedAt, reviewedBy and reviewReason. Timestamps are UTC. Pending rows have null review fields. Amounts and invoice financial fields are outside the payload contract. Extra body fields are ignored.

The default deadline remains five calendar days after issue. An invoice with outstanding debt can be extended at most twice, counting only `APPROVED` rows. The proposed date cannot exceed `originalDueDate.plusDays(15)`, inclusive, even after a previous extension. Billing checks both limits under the invoice lock at submission and approval. An overdue invoice can still qualify when the date window remains open. Rejections and automatic paid closures preserve history without using quota.

The details response combines `originalDueDate`, `effectiveDueDate`, `maxDueDate`, `earliestRequestedDueDate`, `approvedCount`, `remainingApprovals` and `history` in one read snapshot. Calendar dates use `YYYY-MM-DD`. Earliest is the later of tomorrow relative to the effective deadline and today's Vietnam business date. A missing original deadline leaves `maxDueDate` null. Remaining quota is floored at zero.

An unauthenticated request returns 401. An unauthorized role, foreign tenant or unmapped OWNER returns 403. Unknown IDs or a request ID outside the selected invoice return 404. Invalid input returns 400. State conflicts return 409, including `EXTENSION_APPROVAL_LIMIT_REACHED`, `EXTENSION_MAX_DUE_DATE_EXCEEDED` and `EXTENSION_INITIAL_DUE_DATE_MISSING`. DRAFT and CANCELLED are unavailable to tenant history. OWNER scope uses Billing's existing property mapping snapshot and fails closed. Production rollout requires an authoritative source and revocation process. STAFF and CUSTOMER cannot access these routes.

Existing approvals and effective deadlines above the new limits remain intact. New actions still use the original deadline and the full approval history. If the original deadline is missing, details return null for that deadline and the maximum. Billing preserves the effective deadline and history, and refuses otherwise eligible new submissions and approvals with `EXTENSION_INITIAL_DUE_DATE_MISSING`. Billing does not infer an original deadline from the effective one. No schema migration or historical recalculation is required.

| From | Trigger | To | Effective deadline |
|---|---|---|---|
| No pending request | Valid tenant submission | PENDING | Same |
| PENDING | OWNER approves after checking current invoice and date | APPROVED | Requested deadline |
| PENDING | OWNER rejects with reason | REJECTED | Same |
| PENDING | Billing records full payment | CLOSED_PAID | Same |

Terminal states retain their audit data. Repeating the same OWNER decision with the same normalized reason returns the existing row, even when the approval quota is exhausted. A different decision, reviewer or reason conflicts. For CLOSED_PAID, reviewedAt records the automatic closure time, reviewedBy is null and reviewReason is INVOICE_PAID. Partial payment leaves the pending row open while debt remains. Approval, rejection and full payment share the invoice lock. The unique pending_invoice_id key protects concurrent submissions. Approved extensions update the effective deadline and review history atomically. Invoice reads and debt summaries use dueDate for overdue amounts. Callers refresh the invoice and details after a mutation.

### Billing notification events (SOA-11D.3-A/B)

The v1 envelope contains integer `schemaVersion: 1`, UUID strings `eventId`, `recipientUserId` and `entityId`, string `eventType`, ISO 8601 UTC string `occurredAt` and an object `payload`. The recipient is an Auth account UUID and the entity is the invoice UUID. The confirmed payload requires nonblank `title` (up to 160 characters) and `message` (up to 1,000 characters). The consumer assigns the category from its event allowlist and deduplicates by `source_event_id`.

| Event | Trigger and recipient |
|---|---|
| `INVOICE_EXTENSION_REQUESTED` | New `PENDING` request → OWNER. Auth OWNER lookup resolves the recipient for this proposed event. The checked-in consumer does not yet support it. |
| `INVOICE_EXTENSION_RESOLVED` | Transition to `APPROVED` or `REJECTED` → TENANT. Use `Extension.tenantUserId`, captured from the authenticated tenant's Auth UUID after matching it to the invoice. |
| `CLOSED_PAID` | No notification event. |

Structured payload fields below are proposals for agreement with Notification Service. Date values refer to the invoice and request in the transaction that performs the transition.

| Proposed field | Billing source and Java type | JSON type and nullability |
|---|---|---|
| `extensionRequestId` | `Extension.id` · `UUID` | UUID string, non-null |
| `status` | `Extension.status` · `PaymentExtensionService.Status` | Enum string, non-null. REQUESTED uses `PENDING`. RESOLVED uses `APPROVED` or `REJECTED`. |
| `originalDueDate` | `Details.originalDueDate` / `Invoice.originalDueDate` · `LocalDate` | `YYYY-MM-DD` string or null. Billing requires it when submitting or approving. |
| `effectiveDueDate` | `Details.effectiveDueDate` / `Invoice.dueDate` · `LocalDate` | `YYYY-MM-DD` string or null in reads. The extension mutation requires a deadline. Approval sets it to the requested date. Rejection preserves it. |
| `requestedDueDate` | `Extension.requestedDueDate` · `LocalDate` | `YYYY-MM-DD` string, non-null |
| `requestedAt` | `Extension.createdAt` · `Instant` | ISO 8601 UTC string, non-null |
| `resolvedAt` | `Extension.reviewedAt` · `Instant` | ISO 8601 UTC string on RESOLVED. Proposed null on REQUESTED. |

Billing has no `approvedDueDate` field. The proposed payload uses `effectiveDueDate` after approval. Request reasons, review reasons and financial amounts are outside this proposal.

Persistent UTF-8 JSON (maximum 16,384 bytes) is routed via durable topic exchange `rental.events.v1`, key `notification.created.v1`, to durable queue `rental.notifications.v1`. The consumer topology uses DLX `rental.notifications.dlx.v1`, dead routing key `notification.dead.v1` and DLQ `rental.notifications.dead.v1`. A broker ACK with no mandatory return marks the outbox row PUBLISHED. Consumer persistence has its own ACK and deduplication.

Billing V11 adds the outbox foundation. The publisher and scheduler default to disabled. **SOA-11D.3-C.** Billing enqueues `INVOICE_ISSUED` on issue and `PAYMENT_SUCCEEDED` when a ledger application commits for an OWNER manual payment, OWNER-verified collection or verified Payment event. These use the consumer's existing v1 envelope and `title`/`message` payload. The invoice's Auth tenant UUID is the recipient. Legacy invoices without a usable Auth UUID are deferred. Event IDs are derived from the immutable business identity and recipient. STAFF intake and cash handover never enqueue a success notification.

**DEFERRED.** The checked-in consumer does not accept either extension event type. Billing can resolve the OWNER with `GET /internal/auth/owner` and `WORKLOAD_BILLING_OWNER_LOOKUP_CLIENT_SECRET`, but the extension flow awaits consumer agreement and structured field confirmation. Settlement-dependent notifications await a committed ledger application and a supported event contract. RabbitMQ runtime and cross-service E2E still require an isolated broker.

Future full-payment paths must close PENDING extensions in their payment transaction under the same invoice lock.

Payment–Billing workload transport and live checkout remain locked. Extension endpoints use the OWNER and TENANT authorization described above.

## Pricing contracts

Rental exposes contract rentAmount, dates, room ID and tenantProfileId through GET /api/contracts/{id}. Property exposes room monthlyRent as a reference. The Property pricing routes in API_CONTRACT.md are design entries. Angular prefills contract rent and allows transfer of stored meter consumption. Billing verifies context and computes integer VND totals, but receives line quantities and unit prices from the caller. Invoice lines store their calculated snapshot without a meter reading ID or price version.

- Thien / Property. Propose GET /api/properties/{propertyId}/pricing?from=YYYY-MM-DD&to=YYYY-MM-DD within the current property scope. Return propertyId, currency, and versions with versionId, effectiveFrom, effectiveToExclusive, and rates containing chargeCode, unit and unitPrice. Agree on overlapping or missing versions.
- Sang / Rental. Propose GET /api/contracts/{contractId}/billing-context?period=YYYY-MM. Return contractId, roomId, authoritative tenantUserId, status, startDate, endDate, and rentTerms with version, effective date range and contractual monthly amount. Agree on workload authentication and the Property scope check before using it for STAFF writes.
- Billing can snapshot the authoritative terms and pricing version plus meterReadingId for a metered line after business policy is agreed. Historical invoices remain sourced from Billing rows.

HARD-02 and HARD-03 remain blocked pending agreement on proration, waivers, adjustments, allocation, rate precedence, and mid-period price changes.
