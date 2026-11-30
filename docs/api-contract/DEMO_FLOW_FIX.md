# Finance and Rental demo integration

This branch extends dev f47e973. Review Rental changes with Sáng; do not force contract states in SQL.

## API additions

| Method | URL | Role | Input / output |
|---|---|---|---|
| GET | `/api/tenant-profiles` | OWNER | Existing tenant profiles with `id`, `userId`, `fullName`, `phone`, `email` |
| GET | `/api/deposit-receipts?holdId=...` | OWNER/STAFF | Zero or one existing receipt. Property rechecks hold scope using the original user's token. |
| GET | `/api/invoices?contractId=...&period=yyyy-MM` | OWNER | Existing invoices and their lines, matching contract and period |
| POST | `/api/contracts/{id}/deposits` | OWNER | `{"receiptId":"..."}` → existing DepositSummaryResponse |

Deposit application fetches Payment's current `rental-eligibility` using the user's Bearer token.
It requires an eligible OWNER_VERIFIED receipt, the same room and tenant account, matching hold if the contract has one, and DRAFT state. Amount comes from Payment, never from the frontend. Whole receipt amount must not exceed the remaining required deposit.
The contract row and room lock serialize writes. Existing UNIQUE(source_receipt_id) prevents reuse across contracts. Replaying the same receipt on the same contract returns the summary without adding money. Existing UNIQUE(hold_id) is preserved. No schema changes or data rewrites are required.

`PAYMENT_SERVICE_URL` defaults to `http://localhost:8089`. Network failures fail closed with HTTP503; authorization errors remain errors.

## Demo prerequisites and order

1. Auth, Property, Rental, Payment and Billing must run against the intended databases. Frontend local proxy: Auth8081, Property8082, Rental8083, Billing8087, Payment8089. Gateway can also route these APIs.
2. Use an OWNER account. A customer account must exist; create a tenant profile linked to that actual account using the contract form if needed.
3. Property needs a completed viewing and an unexpired PENDING_VERIFICATION hold. This patch consumes existing holds; it does not implement the separate viewing/hold creation UI.
4. In Payment: select property → room → customer hold. Collect the actual agreed deposit, confirm OWNER verification, then explicitly approve the hold. Approval moves the room to RESERVED using Property's existing business API.
5. Create a contract for the same room/customer. Approved hold is loaded from room contract-eligibility. Set rent, required deposit and dates accurately.
6. In contract details: select verified receipt, confirm application. The returned summary controls activation availability. Activate through the existing API only after all conditions are satisfied.
7. In Billing: select ACTIVE contract; room, tenant user ID and rent come from real data. Save meter readings, transfer consumption, enter integer VND rates, create draft, then explicitly issue it.

## Limits to report accurately

- The original collection model permits one receipt per hold. This patch links that receipt; it does not introduce a new multi-installment payment ledger. An underfunded existing receipt remains underfunded. Do not alter its amount, reduce a real contractual deposit merely for demo, or replay it to double count. A separate top-up receipt contract requires agreement between Rental and Payment.
- Applying a receipt is a local Rental transaction with remote Payment validation, not a distributed transaction across services.
- Existing contract activation does not synchronize Property room occupancy. This patch does not bypass or redesign activation.
- JVM/FE tests and a browser run with fixture APIs are not proof that the team's deployed databases and live service credentials are integrated. Perform the live sequence above before claiming acceptance.
