# Finance settlement â€” review checkpoint (2026-12-15)

Draft review only. Not approved for production or merge. Baseline Billing/Payment 1a3a9e8; Rental integration target 202fe0e4a6e05e153662f9cc80b280285ec1f6a2; Notification consumer 6cd52fc. Auth PR #45 merged; the two extra Payment write scopes are approved by the team, live registry/credentials still to be verified. No changes to Rental payloads or verification DTOs.

## Workload contract

Caller `billing-settlement-rental`, audience `rental-service`, prefix `/internal/contracts/{contractId}`:

| Method and suffix | Scope |
|---|---|
| GET /checkout-context | rental.settlement.read |
| GET /deposit-balance | rental.settlement.read |
| GET /finance-operations/{operationId} | rental.settlement.read |
| PUT /deposit-holds/{settlementId} | rental.settlement.allocate |
| POST /deposit-holds/{settlementId}/apply | rental.settlement.allocate |
| POST /deposit-holds/{settlementId}/release | rental.settlement.allocate |
| POST /finance-completion | rental.settlement.complete |

Caller `billing-settlement-payment`, audience `payment-service`:

| Method and path | Scope |
|---|---|
| GET /internal/deposits/{receiptId}/verification | payment.deposits.read |
| GET /internal/settlements/{settlementId}/payment-verification | payment.refunds.read |
| PUT /internal/settlements/{settlementId}/payment-plan | payment.settlements.plan.write |
| PUT /internal/settlements/{settlementId}/cancellation-fence | payment.settlements.cancel |

Rental reads GET `/internal/settlements/{settlementId}/verification` as `rental-billing-settlement` (aud billing-service, billing.settlements.read) and GET `/internal/settlements/{settlementId}/payment-verification` as `rental-payment-settlement` (aud payment-service, payment.settlements.read). No internal endpoints are intended to be exposed via gateway. Payment POST `/api/payments/settlements/{settlementId}/confirm` is OWNER-only; workload credentials do not confirm real funds.

Verification fields follow the agreed contract, including cancellationFenced, cancellationFenceId, pendingFinancialOperations, ledgerFinalized, refundEvidenceFinalized and additionalPaymentEvidenceFinalized as applicable. Payment statuses: NOT_REQUIRED, PENDING, CONFIRMED, CANCELLED. Apply's paymentEvidenceReferences refers to refundEvidenceReferences; additional payment references are separate. Matching durable fence IDs and no financial effects/pending operations are required for release.

## Implemented vs validation

- Billing draft, approval, hold intent/replay, invoice ledger offsets, additional collection, apply, release, completion ACK and settlement notification producer: implemented locally; full cross-service behavior NOT RUN.
- Payment evidence and OWNER manual confirmation: implemented locally. STAFF CASH deposits without confirmed custody handover are excluded. Unknown collector roles fail closed. No new payOS settlement transfer; existing simulated payOS remains for demo. Live eligibility SQL and negative authorization cases NOT RUN.
- Hold authorization: Billing checks approved plan, current checkout/balance, receipt allocations and Payment evidence before recording hold intent. Rental validates caller/scope and allocation. Integrated hold authorization and stale/replay/denial scenarios NOT RUN.
- Completion uses READY_FOR_COMPLETION before Rental completion; Billing COMPLETED only after ACK. Lost-response recovery and notifications require E2E verification.
- Billing migrations V17, V18, V19, V20, V21; Payment V9: source present, NOT RUN on MySQL. Check Flyway against integrated dev before enabling writes.
- Prior targeted steps 01â€“06: 28 test executions passed; Step 07 Payment 7 executions passed (reruns, not 7 new unique tests). Earlier Step 07 Billing count was not supplied in the forwarded log.
- This scope-sync script ran Maven default test for Billing and Payment successfully before writing this report. Actual counts are in local Maven logs. MySQL integration, full integrated regression, live workload authentication, FE/BE E2E and notification delivery: NOT RUN by this script.
- FE Step 08: see PR #26 and actual build/test log; not verified by this script. Gateway route must be present in the BE review checkpoint to use the UI.

## Blocked / next

Keep financial writes disabled until Auth registry/credentials, Rental PR #44, Notification consumer, migration validation and integrated E2E are available. Test refund, additional collection, exact offset, zero deposit, rejection for unhanded STAFF cash, cancellation fence, repeat request and durable completion ACK. Do not merge dev or release against real funds on the basis of this review checkpoint.


## Receipt identity follow-up (2026-12-15)

- Payment receipt customerId must equal the verified Rental checkout tenantUserId at approval preview/approval and before a new Hold intent, for both original receipts and contract top-ups.
- Mismatch fails closed before approval or Hold. Existing durable Hold intent replay retains the original operation ID and payload.
- No scope/DTO change. Billing default regression rerun after this fix; see actual Maven output for counts. MySQL, live Auth and E2E remain NOT RUN until isolated QA evidence is produced.
- Auth PR #45 includes the Payment plan/cancel scopes per team confirmation; #48 merged for Property Lifecycle. Actual QA credentials and cross-service authorization remain to be verified.
