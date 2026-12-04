# Cash receipt confirmation and handover

## API

| Method | Route | Actor | Behavior |
|---|---|---|---|
| GET | `/api/deposit-receipts/me` | CUSTOMER | Own receipts, each with a customer confirmation flag |
| POST | `/api/deposit-receipts/{id}/customer-confirm` | CUSTOMER | Confirm own CASH receipt. Returns 200 for a successful retry, 404 for an unknown or foreign receipt and 409 for an ineligible receipt |
| GET | `/api/deposit-receipts/{id}/history` | OWNER | Receipt audit with actor and UTC timestamps |
| GET | `/api/cash-handovers/available` | OWNER or STAFF | Unbatched STAFF cash. STAFF sees own collections within current Property scope |
| GET | `/api/cash-handovers` | OWNER or STAFF | Requests and receipt lines. STAFF sees own requests within current Property scope |
| POST | `/api/cash-handovers` | STAFF | Send `{"receiptIds":[...]}`. Returns 201. All entries must be the actor's STAFF cash from one assigned property. Backend computes the total. Duplicate submission of a linked receipt returns 409 |
| POST | `/api/cash-handovers/{id}/reconcile` | OWNER | Confirm receipt of the full amount. Returns 200 on repeat without another audit event |

## State and audit

- CUSTOMER confirmation changes REPORTED to CUSTOMER_CONFIRMED and records the time and actor. A later confirmation can be recorded on an already-verified receipt, preserving its verification status. Confirmation has no side effect on Property or Rental.
- Handover uses the existing PENDING → RECEIVED transition in cash_handovers. RECEIVED means reconciled. It records the STAFF requester and time, original receipt links and amount, and the OWNER receiver and time. Receipt audit stores request and reconciliation events. Existing unique receipt linkage and transaction locks prevent two handovers from claiming the same receipt.
- Receipt verification and cash receipt by the OWNER are separate facts. Handover accepts non-cancelled CASH collected as STAFF and does not change the receipt verification status or Rental eligibility. BANK_TRANSFER and direct OWNER collections are outside this queue. A future policy for short handovers, rejection/retry, or required ordering between verification and reconciliation needs group approval.
- Payment V4 adds nullable collected_as, a customer history index and nullable cash_handovers.owner_id. Payment records the actual role for new receipts. Historical rows with unknown collection role stay readable and are excluded from automated handover until their provenance is reviewed. Existing amounts and audit rows are preserved.

## Rental boundary

Rental continues to own its allocation, uniqueness and top-up rules. To reflect BR-11 in Payment, propose that Rental publish an authenticated, durable post-commit allocation event containing receiptId, contractId, amount and actor from its successful allocation. Payment can apply it idempotently in one local transaction, preserving receipt and prior confirmation, verification and handover history. A missing event must be recoverable from Rental via an agreed reconciliation contract. Align verified/eligible semantics for existing retries before enabling TRANSFERRED. This change leaves the cross-service contract open for agreement with Sáng.
