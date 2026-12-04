# SOA-11A invoice lifecycle

## Cancellation and due date

OWNER can call POST /api/invoices/{id}/cancel with {"reason":"Incorrect draft"}. The reason is nonblank and limited to 500 characters. A successful request returns the invoice with cancelledBy, cancelledAt (UTC), and cancellationReason. Only an unpaid, never-issued DRAFT without ledger entries can be cancelled. An identical retry by the same OWNER returns the stored cancellation. A different reason or actor, or a non-cancellable state, returns 409. Issue, cancel and manual payment lock the same invoice row.

Billing V4 adds three nullable cancellation columns. Cancellation preserves the invoice and lines, presents zero outstanding, and excludes that draft from tenant views and debt. The contract-period unique key still includes cancelled rows. Replacement requires an agreed revision, numbering, and publication policy.

Since SOA-11D.1, POST /api/invoices does not require dueDate. Billing ignores that field if a legacy client sends it. A DRAFT response has null issueDate and dueDate. POST /api/invoices/{id}/issue stores the issue date in Asia/Ho_Chi_Minh and the due date five calendar days later in the same transaction. A repeated issue returns 409 and preserves both dates.

Billing projects OVERDUE for ISSUED or PARTIALLY_PAID invoices with positive balance starting the day after the due date in Asia/Ho_Chi_Minh. The due date itself is still on time. A partial payment leaves the effective status OVERDUE while a balance remains. Full payment returns PAID. Reads leave the balance and ledger intact, and Billing adds no penalty or interest.

Billing V4 already allows null due_date. Existing issued invoices keep their stored due dates. An old DRAFT may still have a requested date in storage; the API hides it and replaces it only on successful issue. The stored due_date is the original and currently effective deadline for newly issued invoices. A future extension workflow can preserve that value and track the effective deadline independently.

## Pricing contracts

Rental exposes contract rentAmount, dates, room ID and tenantProfileId through GET /api/contracts/{id}. Property exposes room monthlyRent as a reference. The Property pricing routes in API_CONTRACT.md are design entries. Angular prefills contract rent and allows transfer of stored meter consumption. Billing verifies context and computes integer VND totals, but receives line quantities and unit prices from the caller. Invoice lines store their calculated snapshot without a meter reading ID or price version.

- Thien / Property. Propose GET /api/properties/{propertyId}/pricing?from=YYYY-MM-DD&to=YYYY-MM-DD within the current property scope. Return propertyId, currency, and versions with versionId, effectiveFrom, effectiveToExclusive, and rates containing chargeCode, unit and unitPrice. Agree on overlapping or missing versions.
- Sang / Rental. Propose GET /api/contracts/{contractId}/billing-context?period=YYYY-MM. Return contractId, roomId, authoritative tenantUserId, status, startDate, endDate, and rentTerms with version, effective date range and contractual monthly amount. Agree on workload authentication and the Property scope check before using it for STAFF writes.
- Billing can snapshot the authoritative terms and pricing version plus meterReadingId for a metered line after business policy is agreed. Historical invoices remain sourced from Billing rows.

HARD-02 and HARD-03 remain blocked pending agreement on proration, waivers, adjustments, allocation, rate precedence, and mid-period price changes.
