# Auth–Rental tenant role verifier v1

Implementation candidate for phase 1. Supersedes the earlier proposal for this phase only. Rental provider integration and Finance access acceptance remain pending. Do not enable in a deployed environment until shared QA passes.

## Provider contract (Rental)

POST /internal/tenant-role/verify
- Workload JWT RS256: client_id and sub auth-rental-role-verifier; aud rental-service; exact scope rental.tenant-role.verify.
- Request JSON: targetUserId (UUID), contractId (UUID). No browser status or confirmation flag.
- 200 positive: eligible=true, reasonCode=ELIGIBLE, targetUserId, contractId, tenantProfileId, contractVersion (nonnegative integer, current contract revision), activationOperationId, occupancyId, verifiedAt (UTC ISO-8601 instant).
- 200 negative: eligible=false, reasonCode one of CONTRACT_NOT_FOUND, CONTRACT_NOT_ACTIVE, TENANT_IDENTITY_MISMATCH, ACTIVATION_NOT_CONFIRMED. No unnecessary identity disclosure.
- 400 invalid request, 401 missing/invalid workload token, 403 wrong caller/scope, 409 OCCUPANCY_EVIDENCE_CONFLICT, 503 unavailable.
- Rental reads authoritative ACTIVE contract, matching TenantProfile.userId and consistent durable Property OCCUPY/activation ACK. Reject missing/mismatched evidence and checkout/release conflicts. No mutations. verifiedAt reflects the completed evidence read, not activation time. Synchronize service clocks.

## Auth public entry point

Reuse OWNER-only PATCH /api/users/{id}/role. Example (replace UUIDs with actual values):

```http
PATCH /api/users/{targetUserId}/role
Authorization: Bearer <OWNER JWT>
Content-Type: application/json
Idempotency-Key: 86e47946-b6a7-41ba-a869-4587932b060a
```

```json
{
  "role": "TENANT",
  "reason": "Verified rental contract",
  "contractReference": "00000000-0000-4000-8000-000000000002",
  "contractStatusConfirmed": false
}
```

contractReference must be a canonical nonzero contract UUID. Idempotency-Key must be a canonical nonzero UUID generated once per logical promotion and retained across retries. The legacy confirmation boolean is ignored as evidence. Legacy manual role confirmation configuration is rejected at startup if true. Existing employment transitions keep the old endpoint behavior and do not require this header. TENANT-to-CUSTOMER remains blocked. Gateway CORS allows Idempotency-Key for the existing configured frontend origin.

## Auth implementation and result semantics

- Use the current system's global OWNER authority, checking the real OWNER JWT and current DB role/status/epoch. No new delegated or per-property OWNER model. Confirm this authorization model before enabling in a multi-owner deployment.
- Read actor/target state and successful-operation receipt first. Verify Rental without an open account transaction. Re-read state with a short OWNER locking read, verify the account revisions, ACTIVE CUSTOMER status, evidence identity and freshness. Commit role, tokenVersion increment, RoleChangeLog and tenant_role_grants receipt in the same transaction; stale writes roll back.
- Match all positive response fields, strict JSON types, nonzero UUIDs, reason and current-request time. Reject duplicates/trailing JSON, oversized responses, unknown reasons, malformed and unexpected HTTP statuses. Connection timeout 2s, read timeout 3s, reject responses taking over 6s; freshness at verification and immediately before mutation: at most 10s old, at most 2s clock skew into the future. These are Auth-side validation choices, not distributed locks or a hard wall-clock cancellation guarantee.
- 200 returns normal UserResponse. Re-login to obtain TENANT token. Repeating the same operation after success returns current UserResponse only if actor, target, contract and trimmed reason match and target remains ACTIVE TENANT with the committed tokenVersion. No new verification, audit or token increment on successful replay. Different intent/key reuse or changed account returns 409; a concurrent duplicate can return 409 and may be retried using the same key. Failures do not persist a successful receipt.
- 400 invalid/missing UUID or request; 401 invalid user token; 403 unauthorized OWNER; 404 missing target; 409 disabled integration, ineligible account, Rental denial/conflict, stale account or idempotency conflict; 503 invalid/unavailable verifier. No fallback to caller confirmation, user JWT forwarding or X-Service-Key.

## Configuration (all feature/registry gates default false)

- WORKLOAD_AUTH_ENABLED (existing issuer and signing key configuration)
- WORKLOAD_AUTH_RENTAL_ROLE_VERIFIER_ENABLED
- WORKLOAD_AUTH_RENTAL_ROLE_VERIFIER_SECRET_HASH (BCrypt cost 12)
- AUTH_RENTAL_ROLE_VERIFIER_ENABLED
- AUTH_RENTAL_ROLE_VERIFIER_BASE_URL (HTTPS, or localhost/127.0.0.1 HTTP for local QA)
- AUTH_RENTAL_ROLE_VERIFIER_CLIENT_SECRET (matching secret from secure configuration, never commit)

Auth issues its own narrowly scoped workload token through the existing in-process issuer/registry; no loopback OAuth HTTP request. The dedicated credential is independent of all existing clients. Do not enable until the provider is ready. The new tenant_role_grants table is additive under the current Auth Hibernate ddl-auto=update policy, even when the feature is disabled. Validate schema creation and preservation on a backed-up isolated database copy before deployment. No automatic migration/deployment is performed by this PR.

## Acceptance and boundaries

Phase 1 grants a role based on valid point-in-time evidence, not a guarantee that Rental remains ACTIVE at the instant Auth commits. A read-only verifier cannot make the two services atomic. If the business requires continuous ACTIVE eligibility, implement fencing/revocation coordination before enabling; per-resource authorization still applies. No automatic activation trigger, demotion, receipt access expansion or historical occupancy scope change. Confirm Finance and frontend access to a tenant's own historical receipts, add UI support for stable idempotency keys and fresh login, and run cross-service E2E with exact source SHAs, real workload JWT/JWKS, real Rental/Property evidence, stale-token rejection and failure/race scenarios. The mock-provider tests are not that acceptance.
