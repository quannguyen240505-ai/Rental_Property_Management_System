# SOA-11A invoice lifecycle

## Cancellation and due date

OWNER can call POST /api/invoices/{id}/cancel with {"reason":"Incorrect draft"}. The reason is nonblank and limited to 500 characters. A successful request returns the invoice with cancelledBy, cancelledAt (UTC), and cancellationReason. Only an unpaid, never-issued DRAFT without ledger entries can be cancelled. An identical retry by the same OWNER returns the stored cancellation. A different reason or actor, or a non-cancellable state, returns 409. Issue, cancel and manual payment lock the same invoice row.

Billing V4 adds three nullable cancellation columns. Cancellation preserves the invoice and lines, presents zero outstanding, and excludes that draft from tenant views and debt. The contract-period unique key still includes cancelled rows. Replacement requires an agreed revision, numbering, and publication policy.

Since SOA-11D.1, POST /api/invoices does not require dueDate. Billing ignores that field if a legacy client sends it. A DRAFT response has null issueDate and dueDate. POST /api/invoices/{id}/issue stores the issue date in Asia/Ho_Chi_Minh and the due date five calendar days later in the same transaction. A repeated issue returns 409 and preserves both dates.

Billing projects OVERDUE for ISSUED or PARTIALLY_PAID invoices with positive balance starting the day after the due date in Asia/Ho_Chi_Minh. The due date itself is still on time. A partial payment leaves the effective status OVERDUE while a balance remains. Full payment returns PAID. Reads leave the balance and ledger intact, and Billing adds no penalty or interest.

Billing V4 already allows null due_date. Billing V5 copies the stored deadline of historical issued invoices to original_due_date and clears legacy pre-issue draft deadlines. At issue time Billing writes both originalDueDate and dueDate using the five-day rule. The invoice API exposes originalDueDate as the original deadline and dueDate as the effective deadline. Drafts return null for both.

## Payment extensions

All paths below are relative to `/api/invoices/{invoiceId}/payment-extensions`.

| Method and suffix | Actor | Body | Success |
|---|---|---|---|
| POST | TENANT with own outstanding invoice | `{"reason":"Waiting for salary","requestedDueDate":"YYYY-MM-DD"}` | 201, new PENDING request |
| GET | OWNER or TENANT with own published invoice | — | 200, newest-first request history |
| POST `/{requestId}/approve` | OWNER | `{"reviewReason":"Approved after review"}` | 200, approved request |
| POST `/{requestId}/reject` | OWNER | `{"reviewReason":"Insufficient information"}` | 200, rejected request |

Request and review reasons are required and limited to 500 characters. Dates use Asia/Ho_Chi_Minh. The proposed deadline must follow the effective deadline and be today or later. Each history row returns id, invoiceId, tenantUserId, reason, requestedDueDate, dueDateBeforeRequest, status, createdAt, reviewedAt, reviewedBy and reviewReason. Timestamps are UTC. Pending rows have null review fields. Amounts and invoice financial fields are outside the payload contract. Extra body fields are ignored.

An unauthenticated request returns 401. An unauthorized role or a foreign tenant returns 403. Unknown IDs or a request ID outside the selected invoice return 404. Invalid input returns 400. A non-payable invoice, existing pending request, conflicting decision or deadline that has become invalid at approval returns 409. DRAFT and CANCELLED are unavailable to tenant history. OWNER scope follows the existing Billing authorization. STAFF has no access to these routes.

| From | Trigger | To | Effective deadline |
|---|---|---|---|
| No pending request | Valid tenant submission | PENDING | Same |
| PENDING | OWNER approves after checking current invoice and date | APPROVED | Requested deadline |
| PENDING | OWNER rejects with reason | REJECTED | Same |
| PENDING | Billing records full payment | CLOSED_PAID | Same |

Terminal states retain their audit data. Repeating the same OWNER decision with the same normalized reason returns the existing row. A different decision, reviewer or reason conflicts. For CLOSED_PAID, reviewedAt records the automatic closure time, reviewedBy is null and reviewReason is INVOICE_PAID. Approval, rejection and full payment share the invoice lock. The unique pending_invoice_id key protects concurrent submissions. Approved extensions update the effective deadline and review history atomically. Invoice reads and debt summaries use dueDate for overdue amounts. Callers refresh the invoice and history after a mutation.

Notification requires a cross-service contract for tenant submissions to OWNER and review outcomes to TENANT. Agree on event types, recipient scope, payload privacy, post-commit delivery and deduplication with Quân before enabling notifications. Future Billing payment-application paths must close PENDING extensions in their full-payment transaction, using the same invoice lock.

## Pricing contracts

Rental exposes contract rentAmount, dates, room ID and tenantProfileId through GET /api/contracts/{id}. Property exposes room monthlyRent as a reference. The Property pricing routes in API_CONTRACT.md are design entries. Angular prefills contract rent and allows transfer of stored meter consumption. Billing verifies context and computes integer VND totals, but receives line quantities and unit prices from the caller. Invoice lines store their calculated snapshot without a meter reading ID or price version.

- Thien / Property. Propose GET /api/properties/{propertyId}/pricing?from=YYYY-MM-DD&to=YYYY-MM-DD within the current property scope. Return propertyId, currency, and versions with versionId, effectiveFrom, effectiveToExclusive, and rates containing chargeCode, unit and unitPrice. Agree on overlapping or missing versions.
- Sang / Rental. Propose GET /api/contracts/{contractId}/billing-context?period=YYYY-MM. Return contractId, roomId, authoritative tenantUserId, status, startDate, endDate, and rentTerms with version, effective date range and contractual monthly amount. Agree on workload authentication and the Property scope check before using it for STAFF writes.
- Billing can snapshot the authoritative terms and pricing version plus meterReadingId for a metered line after business policy is agreed. Historical invoices remain sourced from Billing rows.

HARD-02 and HARD-03 remain blocked pending agreement on proration, waivers, adjustments, allocation, rate precedence, and mid-period price changes.
