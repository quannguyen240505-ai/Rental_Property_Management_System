# Rental Finance Completion - Integration Guide
## 1. Delivery checkpoint
- Owner: Sang
- Branch: feature/sang/finance-completion-mvp
- Verified code SHA: 99dc142f7ed781a984a72cbbbf459989af5a261f
- Verification date: 2026-12-14
- Unit/HTTP/Controller tests: 252 passed
- MySQL integration tests: 114 passed
- Total: 366 passed
- Failures/errors/skipped: 0
Local regression passed.
Cross-service acceptance remains pending.
Do not enable production integration or merge dev yet.
## 2. Responsibilities
- Rental: contract lifecycle, deposit accounting,
  durable finance ACKs and lifecycle recovery.
- Billing: settlement orchestration, ledger and offsets.
- Payment: refund, additional payment and eligible receipts.
- Property: occupancy, hold consumption and room lifecycle.
- Auth: workload credentials, token issuance and JWKS.
Services must not mutate another service's database.
## 3. Database migrations
- V10__finance_deposit_foundation.sql
- V11__finance_completion_release_intent.sql
- V12__property_activation_lifecycle.sql
Main tables:
- rental_deposit_balances
- rental_deposit_holds
- rental_deposit_hold_receipts
- rental_finance_operations
- rental_finance_completions
- rental_property_activation_intents
- rental_property_release_intents
Do not modify applied migrations.
## 4. Workload authorization
Inbound caller: billing-settlement-rental
Audience: rental-service
Common API prefix:
/internal/contracts/{contractId}
| Method | Path suffix | Required scope |
|---|---|---|
| GET | /checkout-context | rental.settlement.read |
| GET | /deposit-balance | rental.settlement.read |
| PUT | /deposit-holds/{settlementId} | rental.settlement.allocate |
| POST | /deposit-holds/{settlementId}/apply | rental.settlement.allocate |
| POST | /deposit-holds/{settlementId}/release | rental.settlement.allocate |
| POST | /finance-completion | rental.settlement.complete |
| GET | /finance-operations/{operationId} | rental.settlement.read |
Require valid RS256 workload JWT, trusted issuer,
expected audience, caller identity and exact scope.
User JWTs cannot replace workload authentication.
## 5. Rental API contracts
All IDs use UUID.
All financial amounts use integer VND.
### Checkout context response
- checkoutId
- contractId
- roomId
- propertyId
- tenantUserId
- checkoutDate
- usedRoomOnCheckoutDate
- contractStatus
- handoverConfirmedAt
Occupancy identity must originate from an acknowledged
Property activation intent.
handoverConfirmedAt currently uses LocalDateTime.
Timezone interpretation requires integration confirmation.
### Deposit balance response
- contractId
- balanceVersion
- currency
- totalAppliedAmount
- heldAmount
- consumedAmount
- refundedAmount
- availableAmount
- receipts
Receipt fields:
- sourceReceiptId
- appliedAmount
- remainingAmount
Invariant:
availableAmount = totalAppliedAmount
    - heldAmount - consumedAmount - refundedAmount
### Deposit Hold request
```json
{
  "operationId": "10000000-0000-4000-8000-000000000001",
  "checkoutId": "20000000-0000-4000-8000-000000000001",
  "expectedBalanceVersion": 0,
  "amount": 500000,
  "receipts": [
    {
      "sourceReceiptId": "30000000-0000-4000-8000-000000000001",
      "amount": 500000
    }
  ]
}
```
Require ACTIVE contract, matching checkout, explicit
balance version and valid unique receipt allocations.
Allocation sum must equal the requested hold amount.
ACK status: HELD.
### Deposit Apply request
```json
{
  "operationId": "10000000-0000-4000-8000-000000000002",
  "checkoutId": "20000000-0000-4000-8000-000000000001",
  "expectedBalanceVersion": 1,
  "debtOffsetAmount": 200000,
  "deductionOffsetAmount": 100000,
  "refundPaidAmount": 200000,
  "billingLedgerReferences": ["ledger-1"],
  "paymentEvidenceReferences": ["refund-1"]
}
```
Require PROCESSING settlement and HELD deposit.
Debt offset + deduction offset + verified refund
must equal held amount.
Request evidence must match trusted upstream evidence.
Apply paymentEvidenceReferences corresponds to
Payment refundEvidenceReferences.
ACK status: APPLIED.
### Deposit Release request
```json
{
  "operationId": "10000000-0000-4000-8000-000000000003",
  "checkoutId": "20000000-0000-4000-8000-000000000001",
  "expectedBalanceVersion": 1
}
```
Release is an alternative to Apply.
Require CANCELLED settlement, releaseAllowed=true,
matching durable cancellation fences, no financial
impact and no pending financial operations.
Timeout or zero amounts alone cannot authorize Release.
ACK status: RELEASED.
### Finance Completion request
```json
{
  "operationId": "10000000-0000-4000-8000-000000000004",
  "checkoutId": "20000000-0000-4000-8000-000000000001",
  "settlementId": "40000000-0000-4000-8000-000000000001"
}
```
Require READY_FOR_COMPLETION settlement, no outstanding
debt, finalized refund/additional payment obligations,
resolved deposit accounting and required Apply ACK.
Rental atomically persists:
- ENDED contract status.
- Finance Completion ACK.
- Finance completion record.
- Property Release intent.
Billing may mark COMPLETED only after receiving
the durable Rental completion ACK.
Property release runs separately after commit.
ACK status: COMPLETED.
## 6. Durable operation ACK
```json
{
  "ackId": "50000000-0000-4000-8000-000000000001",
  "operationId": "10000000-0000-4000-8000-000000000001",
  "settlementId": "40000000-0000-4000-8000-000000000001",
  "contractId": "60000000-0000-4000-8000-000000000001",
  "status": "HELD",
  "amount": 500000,
  "committedAt": "2026-12-14T10:00:00Z"
}
```
Completion amount may be null.
Exact operation replay returns the original ACK
before current balance-version validation.
Changed payload under the same operation ID is rejected.
After timeout, query:
GET /internal/contracts/{contractId}/finance-operations/{operationId}
Or replay the exact original request.
Do not generate a replacement operation ID merely
because the previous HTTP response was lost.
## 7. Trusted Finance Evidence
### Billing verification
Client ID: rental-billing-settlement
Audience: billing-service
Scope: billing.settlements.read
GET /internal/settlements/{settlementId}/verification
Response fields:
- settlementId: UUID
- checkoutId: UUID
- contractId: UUID
- settlementStatus: String
- debtOffsetAmount: Long
- deductionOffsetAmount: Long
- refundDueAmount: Long
- additionalDueAmount: Long
- outstandingAmount: Long
- billingLedgerReferences: List<String>
- depositApplyAckId: UUID, nullable
- releaseAllowed: Boolean
- financeCompletedAt: Instant, nullable
- cancellationFenced: Boolean
- cancellationFenceId: UUID, nullable when unfenced
- pendingFinancialOperations: Boolean
- ledgerFinalized: Boolean
### Payment verification
Client ID: rental-payment-settlement
Audience: payment-service
Scope: payment.settlements.read
GET /internal/settlements/{settlementId}/payment-verification
Response fields:
- settlementId: UUID
- checkoutId: UUID
- contractId: UUID
- refundPaidAmount: Long
- additionalPaidAmount: Long
- refundStatus: String
- additionalPaymentStatus: String
- refundEvidenceReferences: List<String>
- paymentEvidenceReferences: List<String>
- verifiedAt: Instant
- cancellationFenced: Boolean
- cancellationFenceId: UUID, nullable when unfenced
- pendingFinancialOperations: Boolean
- refundEvidenceFinalized: Boolean
- additionalPaymentEvidenceFinalized: Boolean
Payment statuses confirmed by Quoc:
- NOT_REQUIRED
- PENDING
- CONFIRMED
- CANCELLED
NOT_REQUIRED must represent a verified absent obligation.
CONFIRMED must have durable, final financial evidence.
CANCELLED must represent safely cancelled obligations.
Both cancellation fence IDs must match and be non-null
when Release is authorized.
After cancellation fencing, upstream services must prevent
new financial operations for that settlement.
TrustedRentalFinanceEvidenceAdapter implements both:
- RentalFinanceEvidenceClient
- RentalFinanceCompletionEvidenceClient
The adapter rejects missing metadata, invalid identities,
negative amounts, duplicate references, unsupported
statuses, conflicting fences and insufficient finality.
Apply permits an unresolved additional-payment obligation
when no financial operation is currently pending.
Completion requires all obligations finalized.
Actual upstream immutability and fence enforcement
must be verified through cross-service tests.
## 8. Property Lifecycle
Client ID: rental-property-lifecycle
Audience: property-service
Proposed scope: property.rooms.write
POST /internal/rooms/{roomId}/occupy
Request fields:
- operationId
- contractId
- propertyId
- occupancyId
- tenantUserId
- holdId (nullable)
POST /internal/rooms/{roomId}/release
Request fields:
- operationId
- contractId
- propertyId
- occupancyId
Common ACK fields:
- operationId
- contractId
- propertyId
- roomId
- occupancyId
- roomStatus
- appliedAt
Occupy requires OCCUPIED ACK.
Release requires AVAILABLE ACK.
Rental remains DRAFT until valid Occupy ACK.
Property must provide durable idempotency, occupancy
persistence, valid hold consumption and stale protection.
Retry preserves operation and occupancy identity.
Legacy contracts without verified occupancy identity
must not be released automatically.
## 9. Configuration
| Property | Default |
|---|---|
| rental.workload.internal-enabled (`RENTAL_WORKLOAD_INTERNAL_ENABLED`) | false |
| rental.workload.issuer (`RENTAL_WORKLOAD_ISSUER`) | empty |
| rental.workload.jwks-url (`RENTAL_WORKLOAD_JWKS_URL`) | empty |
| rental.workload.billing-client-id | billing-settlement-rental |
| rental.outbound.auth-base-url | empty |
| rental.outbound.finance-enabled | false |
| rental.outbound.billing-base-url | empty |
| rental.outbound.billing-client-secret | empty |
| rental.outbound.payment-base-url | empty |
| rental.outbound.payment-client-secret | empty |
| rental.outbound.property-enabled | false |
| rental.outbound.property-base-url | empty |
| rental.outbound.property-client-secret | empty |
| rental.lifecycle.retry-enabled | false |
| rental.lifecycle.retry-batch-size | 10 |
| rental.lifecycle.retry-delay-ms | 30000 |
| rental.lifecycle.retry-initial-delay-ms | 15000 |
Scheduler requires property-enabled and retry-enabled.
Auth endpoint: POST /oauth2/token
Use client_credentials, audience, scope and encoded
HTTP Basic client credentials.
Never commit secrets, signing keys or access tokens.
HTTP transport:
- HTTPS except permitted loopback HTTP.
- Redirects disabled.
- Connection timeout: 3 seconds.
- Exchange deadline: 5 seconds per exchange.
- Maximum response size: 1 MiB.
- One token refresh on resource HTTP 401.
- No automatic business-request retry on 403/409/5xx.
## 10. HTTP errors
| Status | Meaning |
|---|---|
| 200 | Successful response or durable ACK |
| 400 | Invalid request |
| 401 | Invalid or missing workload token |
| 403 | Unauthorized caller/scope |
| 404 | Resource not found |
| 409 | Business conflict or inconsistent evidence |
| 503 | Missing/unavailable trusted verification |
Never interpret 409 as successful completion.
## 11. Regression
```powershell
mvn -f rental-service/pom.xml clean verify -Pmysql-it "-Deureka.client.enabled=false"
```
Use rental_test and RENTAL_TEST_DB_PASSWORD.
Do not run destructive tests against production databases.
Verified code SHA:
99dc142f7ed781a984a72cbbbf459989af5a261f
252 Unit/HTTP/Controller tests passed.
114 MySQL integration tests passed.
366 total tests passed.
Tests cover accounting, optimistic version checks,
durable replay, rollback, concurrency, security,
HTTP transport, controller validation, lifecycle recovery
and trusted financial evidence validation.
Local mock-based and MySQL integration tests do not
prove actual cross-service E2E correctness.
## 12. Remaining integration acceptance gates
- [ ] Auth registry and actual workload token integration.
- [ ] Actual Billing/Payment verification endpoints.
- [ ] Durable finality and cancellation fence enforcement.
- [ ] Verify evidence is not reused across settlements.
- [ ] Verify Billing Hold authorization.
- [ ] Exclude STAFF deposits pending handover from eligible
      deposit evidence while retaining OWNER visibility.
- [ ] Verify required-deposit and applied-deposit invariants.
- [ ] Verify Property Occupy/Release and stale protection.
- [ ] Verify lost ACK and restart recovery across services.
- [ ] Verify real controller + security + database requests.
- [ ] Review legacy occupancy identity reconciliation.
- [ ] Review Apply v1/v2 replay compatibility.
- [ ] Review effective checkout and occupancy interval closure.
- [ ] Review timezone and error response consistency.
- [ ] Review multi-replica scheduler coordination.
- [ ] Review migration compatibility with dev.
- [ ] Run group integration regression.
No new schema fields or expanded financial scope
without an actual integration blocker.
Do not merge dev or enable production integration
until the required acceptance gates pass.
## 13. Checkpoint history
| Checkpoint | SHA |
|---|---|
| Deposit Foundation | 694bd38 |
| Deposit Hold | f4fd372 |
| Apply/Release | d51ef18 |
| Finance Completion | 73a9cfb |
| Lifecycle Foundation | 71cf972 |
| Lifecycle Orchestration | d769446 |
| Internal APIs and JWT | 9024fa8 |
| HTTP Transport | 400db6c |
| Recovery Worker | 2abd6d4 |
| Hardening Tests | c4b382b |
| Controller Validation | 54921ef |
| Trusted Finance Evidence | 99dc142 |
## 14. Auth PR 45 and Tenant Recipients integration
Settlement authorization follows Auth PR #45:
- rental.settlement.read: Checkout Context, Deposit Balance,
  Finance Operation ACK.
- rental.settlement.allocate: Hold, Apply, Release.
- rental.settlement.complete: Finance Completion.
Caller: billing-settlement-rental.
Audience: rental-service.
Tenant Recipient Lookup:
GET /internal/properties/{propertyId}/tenant-user-ids?asOf=YYYY-MM-DD
Caller: property-rental-lookup.
Audience: rental-service.
Scope: rental.tenants.read.
Rental uses a single workload security chain for both
Finance and Tenant Recipient endpoints.
Caller identity and scope must both match each route.
The old seven Finance scopes are no longer accepted.
User API authorization remains separate.
Recipient outbound Property lookup retains its existing
app.workload configuration and now reuses the hardened
Rental workload HTTP and token implementations.
Recipient outbound configuration:
- app.workload.enabled=true
- app.workload.token-uri: Auth /oauth2/token endpoint.
- app.workload.client-id=rental-property-lookup
- app.workload.client-secret: independent secret.
- app.property.base-url: Property service base URL.
Recipient inbound authorization additionally requires
rental.workload.internal-enabled=true and the trusted
issuer/JWKS configuration.
The Auth tenant-role verifier also requires
`RENTAL_TENANT_ROLE_VERIFIER_ENABLED=true`. It accepts only the workload
client `auth-rental-role-verifier`, audience `rental-service`, and a
single scope claim `rental.tenant-role.verify`. Both request UUIDs must be nonzero.
Property room lookup uses:
GET /internal/properties/{propertyId}/room-ids
Client: rental-property-lookup.
Audience: property-service.
Scope: property.rooms.read.
Property 404 is preserved. Auth errors, malformed JSON,
oversized responses and unavailable upstream services
fail closed with 503. Resource 401 permits one token
refresh. Redirects are never followed.
The legacy WorkloadTokenClient is now a compatibility
facade over RentalWorkloadTokenClient.
The Property lifecycle identity rental-property-lifecycle
and property.rooms.write scope have been agreed with Thien.
Auth registry confirmation is still required.
The 366-test result above describes the previous code
checkpoint.
Integrated regression after Auth PR #45 and Tenant
Recipients PR #39:
- Verification date: 2026-12-14.
- Unit/HTTP/Controller tests: 295 passed.
- MySQL integration tests: 115 passed.
- Total: 410 passed.
- Failures/errors/skipped: 0.
- Maven BUILD SUCCESS.
Regression covers the three registered Settlement scopes,
legacy scope rejection, caller isolation, shared JWT
validation and Tenant Recipient Lookup.
Actual cross-service E2E remains pending.
## 15. Workload transport consolidation
Verification date: 2026-12-14.
- Unit/HTTP/Controller tests: 303 passed.
- MySQL integration tests: 115 passed.
- Total regression: 418 passed.
- Failures/errors/skipped: 0.
- Maven BUILD SUCCESS.
Recipient workload transport now reuses the hardened
Rental HTTP and workload token implementations.
Additional regression verifies:
- URL-encoded Basic client credentials.
- Rejection of incorrect granted scopes.
- One token refresh after resource HTTP 401.
- Repeated HTTP 401 rejection.
- Redirect protection.
- Oversized response rejection.
- Auth HTTP 404 is not treated as Property HTTP 404.
- Rejection of unexpected client identities.
Property integration candidate:
- Branch: integration/thien/property-lifecycle-final
- SHA: 2de6baa571502149dcb430fd2e0b71e4d6771033
Property lifecycle and recipient lookup contracts
remain compatible with Rental.
Actual inter-service E2E remains pending.
## 16. Tenant Recipient E2E acceptance
Status: PASSED.
Tested checkpoints:
- Rental: 7c326ba3fcaac1e57058448dc82bd9bb9c45adeb
- Auth: c0f0a432fb0b5a88af294f964f858fe35db84183
- Property: 2de6baa571502149dcb430fd2e0b71e4d6771033
- Property integration PR: #47.
Independent Rental regression:
- Unit/HTTP/Controller: 303/303 PASS.
- MySQL Integration: 115/115 PASS.
- Total: 418/418 PASS.
Real inter-service E2E:
- Auth and receiver security: 12/12 PASS.
- Tenant Recipient business checks: 10/10 PASS.
- Property outage and recovery: 2/2 PASS.
- Total: 24/24 PASS.
Auth, Property and Rental ran on loopback with
independent test credentials and isolated MySQL schemas.
Verified actual RSA JWKS, workload token issuance,
scope and audience restrictions, receiver authorization,
Property room lookup, recipient deduplication,
property isolation, contract status and date filtering,
missing resources and empty properties.
Property outage returned HTTP 503 from Rental.
After Property restart, Rental returned the original
eligible tenant UUID set without restarting Rental.
Evidence:
- evidence/tenant-recipient-e2e-report.json
The business checks used synthetic SQL fixtures.
They do not establish acceptance of contract activation,
Property occupancy lifecycle or Finance Settlement.
Remaining integration gates:
- Property Lifecycle workload registry.
- Occupy/Release, lost ACK and stale protection E2E.
- Durable lifecycle intent restart recovery.
- STAFF deposit eligibility verification.
- Billing Hold Authorization verification.
- Finance Settlement E2E.
PR #44 remains unmerged pending final integration review.
