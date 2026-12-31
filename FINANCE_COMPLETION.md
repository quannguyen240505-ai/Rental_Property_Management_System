# Finance completion for Quoc

## Implemented

- Original immutable hold receipt and OWNER verification remain unchanged.
- Separate DRAFT-contract topup receipts, explicit OWNER verification, Rental application and authoritative balance. All collected topups reserve the budget even before application; the original receipt cannot be replayed or edited to simulate additional money.
- Billing checks the actual ACTIVE Rental contract, tenant account, room, property and billing period before creation/issue.
- OWNER records confirmed cash/bank-transfer invoice payments, partially or fully. Invoice row locks, global retry keys and unique per-invoice manual references protect the local transaction from duplicate/overpayment. The ledger and paid balance commit together.
- OWNER published-invoice debt summary; TENANT own published invoices, pagination and personal debt. The authenticated subject is enforced on the server.
- Financial request keys survive page reloads. OWNER can reconcile a lost invoice-payment response by its key.

## API additions

| Method | Path | Role | Body/result |
|---|---|---|---|
| GET/POST | `/api/payments/contracts/{contractId}/deposit-topups` | OWNER | POST: amount, paymentMethod, evidenceUrl (optional), idempotencyKey UUID |
| POST | `/api/payments/contracts/{contractId}/deposit-topups/{receiptId}/verify` | OWNER | Explicit verification of actual receipt |
| GET | `/api/payments/contracts/{contractId}/deposit-topups/{receiptId}/rental-eligibility` | OWNER | Bound contract/room/customer, verified/eligible |
| POST | `/api/contracts/{contractId}/deposits/topups` | OWNER | receiptId only; amount fetched from Payment |
| POST | `/api/invoices/{id}/manual-payments` | OWNER | amount, paymentMethod CASH/BANK_TRANSFER, reference, idempotencyKey UUID |
| GET | `/api/invoices/{id}/manual-payments/{key}` | OWNER | Current authoritative invoice if that payment was recorded; otherwise 404 |
| GET | `/api/debts` | OWNER | Published invoice count/total/paid/outstanding/overdue |
| GET | `/api/invoices/me?page=0&size=20` | TENANT | Own published invoices, size 1..100 |
| GET | `/api/debts/me` | TENANT | Own published invoice totals |

UI: DRAFT contract detail includes topup controls; `/owner/billing` includes manual collection and debt; `/tenant/invoices` is available only to TENANT.

## Runtime

Keep the intended existing Auth credentials and databases. Run the updated Property, Rental, Billing and Payment source, not an older checkout. Direct local FE proxy uses Auth8081, Property8082, Rental8083, Billing8087, Payment8089. Billing's default port remains8084, so set `BILLING_PORT=8087` for that proxy. Set `EUREKA_ENABLED=false` when running directly without the registry. The default FE start command still uses Gateway8080; direct mode is `npx ng serve --proxy-config proxy.payment-local.json --port 4200`.

Billing and Payment use `RENTAL_SERVICE_URL` (default8083) and `PROPERTY_BASE_URL` (default8082); Rental's existing `PAYMENT_SERVICE_URL` defaults8089. Preserve `AUTH_INTERNAL_SERVICE_KEY` and DB environment values; no credentials are bundled. For low-memory Windows demos, bound each application JVM with `-Xms64m -Xmx384m -XX:+UseSerialGC`.

`tools/Check-FinanceRuntime.ps1` reports listeners and whether their Java command lines include this checkout; it changes no processes or data. Missing source evidence is reported for inspection, not treated as proof of a stale process.

V3 migrations add topup tables/audit and manual-payment metadata/uniqueness. Flyway remains validating and non-baselining. Duplicate historical manual references cause migration failure rather than silent reconciliation. Back up the intended databases before an initial application of the new migrations.

## Verification on this revision

- Billing: 68 tests passed; Payment: 89; Rental: 127 (284 total, no failures/errors).
- Frontend: 50 files / 281 tests passed; production build passed; production dependency audit: 0 vulnerabilities.
- Tests include integer VND, blocked fractional/unsafe values, explicit money confirmation, retry identities, foreign tenant/DRAFT access and fail-closed remote contract checks.
- Real MySQL integration test sources compile and are wired into CI. They cover same-key races, different-key overpayment, duplicate-reference rollback, topup verification audit and personal debt isolation. They have NOT executed successfully in this environment: MySQL startup is blocked at UNIX-socket creation. Do not mark these tests passed or merge solely from the unit results.
- The browser fixture regression has been extended to the topup and partial-payment flow and passes Node syntax checking. Chromium execution is also blocked by host UNIX-socket restrictions; the updated browser scenario has NOT passed here. Fixture APIs would still not establish live multi-service/database acceptance.

## Remaining acceptance / scope

Create a real new eligible room/customer/hold; collect and verify its actual receipt; approve; create matching DRAFT contract; apply base receipt; collect/verify/apply any actual missing deposit; activate through Rental. Then record real meters, create and issue an ACTIVE-contract invoice, record a partial manual payment and verify remaining debt as OWNER and the matching TENANT. Test a foreign tenant as well. Capture actual responses on the intended Windows databases. Never force ACTIVE through SQL.

Online payment provider checkout and signed callbacks are pending the team's sandbox/provider specification. Manual bank transfer recording does not implement a gateway. Rental application is a local transaction with remote validation, not a distributed transaction. Existing activation does not update Property occupancy; coordinate that separate Rental/Property behavior with the responsible teammates.

Delivery is not a merge approval. GitHub write access was denied for this session; no branch/PR/check PASS is claimed on GitHub. Push the supplied commits to feature branches, open draft PRs into dev, and wait for the MySQL jobs and live acceptance before merge.

## Finance backlog

- VER-08. Define an audited manual disposition for existing STAFF collections in `RECONCILIATION_REQUIRED`. Require original evidence of actual receipt time and check it against the matching OWNER approval. Preserve the original cash handover, collection, and approval history. If the original receipt time is unproven, retain the unresolved case without applying a payment or consuming the approval.
