# Auth -> Rental: CUSTOMER to TENANT Role Verifier (PROPOSAL)

Status: **DRAFT / CONTRACT DISCUSSION ONLY**. No endpoint or role-granting code is implemented by this document. Requires joint approval from Quân (Auth), Sáng (Rental), and review of authorization rules. Do not enable until completed and tested.

## Goal and security boundary

Auth is the sole service that can change Auth user roles. Rental is the authoritative verifier of rental contract, tenant-profile identity and durable Property OCCUPY/activation evidence. A request from the browser or untrusted client must **never** directly trigger a role grant by claiming `contractId`, `ACTIVE` or a confirmation flag.

## Proposed internal route and caller

- Method/path: `POST /internal/tenant-role/verify` **on Rental** (provisional; Sáng confirms route before coding).
- Caller: Auth Service only, using a dedicated workload credential.
- Client ID: `auth-rental-role-verifier` (provisional).
- JWT audience: `rental-service`; exact scope: `rental.tenant-role.verify`.
- No wildcard, write, finance, occupancy or other scopes. The client must be disabled by default; keep secret/configuration outside source control.
- Rental validates RS256/JWKS issuer, signature, expiration, audience, client ID/sub and scope. User JWTs must not be accepted as workload tokens.

## Proposed request

```json
{
  "targetUserId": "00000000-0000-0000-0000-000000000001",
  "contractId": "00000000-0000-0000-0000-000000000002"
}
```

Auth must independently authenticate and authorize the initiating operation **before calling Rental**. Phase 1 proposes using the existing OWNER-only `PATCH /api/users/{id}/role` in `UsersController`, after successful Rental activation. Reuse `UserManagementService.setRole`, `RolePolicy`, and `RoleChangeLog`; do not introduce another public endpoint or an automatic Rental-to-Auth trigger. OWNER resource-level authority must be confirmed, not assumed from the OWNER role alone. No authorization may be inferred solely from the workload token or user-supplied identifiers.

## Proposed response

```json
{
  "eligible": true,
  "targetUserId": "00000000-0000-0000-0000-000000000001",
  "contractId": "00000000-0000-0000-0000-000000000002",
  "tenantProfileId": "00000000-0000-0000-0000-000000000003",
  "reasonCode": "ELIGIBLE"
}
```

For ineligible cases, use `eligible: false` and a stable, non-sensitive `reasonCode`; omit authoritative IDs unless their identity has been verified. Candidate denial codes: `CONTRACT_NOT_FOUND`, `CONTRACT_NOT_ACTIVE`, `TENANT_IDENTITY_MISMATCH`, `ACTIVATION_NOT_CONFIRMED`, `OCCUPANCY_EVIDENCE_MISSING`, `OCCUPANCY_EVIDENCE_CONFLICT`. These names are proposed, not yet implemented.

## Required Rental checks

1. Read the contract from its authoritative database, not from request flags.
2. Resolve tenant profile on the contract and verify its linked Auth UUID exactly matches `targetUserId`.
3. Require contract status `ACTIVE` and durable activation/OCCUPY evidence that matches contract, room, Property, tenant Auth UUID and current role eligibility window.
4. Handle pending ACK, rollback, missing/inconsistent evidence and races **fail closed**; distinguish verified absence from temporary upstream unavailability.
5. Do not mutate roles, invoices or deposits; verifier must be read-only and must not accept client-provided status/confirmation fields.

## Proposed HTTP/error policy

- `200`: definitive business eligibility result (eligible true/false with reason code).
- `400`: malformed or missing identifiers.
- `401`: invalid/missing workload token, including invalid audience if the Rental JWT decoder rejects it.
- `403`: authenticated workload without required client/scope authorization. Align exact status behavior with Rental security tests.
- `409`: conflict, ambiguous or incomplete authoritative evidence.
- `503`: dependent service/storage unavailable or timeout.

Any `409`, `503`, network timeout or unexpected response is **NOT ELIGIBLE** for role issuance. No silent fallback to contract status alone.

## Required Auth checks

- Verify initiating user/process authority based on an explicitly approved role-grant policy.
- Verify request/response correlation: returned `targetUserId` and `contractId` must match requested values and authoritative tenant identity.
- Prevent TOCTOU: define freshness/revalidation policy and a single authoritative commit point before changing role; any source version drift must deny/retry verification.
- The existing `AppUser` stores one role. Phase 1 proposes replacing CUSTOMER with TENANT, only for an ACTIVE account; OWNER/STAFF are not eligible. Keep `app.role-management.manual-confirmation-enabled=false`; a request's `contractStatusConfirmed` is not authoritative. Preserve existing employment-role rules. Make a verified replay idempotent without an extra token-version increment or audit row; use a durable operation identity and concurrency control.
- In one Auth transaction, change role, increment `tokenVersion` and persist the existing role-change audit. Require a fresh login to obtain TENANT JWT. Existing Auth decoder checks current role, account status and token version; Auth introspection reuses it. Verify stale-token rejection through Gateway, Property, Rental, Billing, Payment and Notification in live QA. No system-wide revocation claim before those tests.
- Emit audit evidence without leaking workload or user credentials.

## Contract test/acceptance checklist

- Eligible ACTIVE contract with matched tenant identity and acknowledged OCCUPY evidence.
- Contract DRAFT/ENDED, missing or mismatched profile/Auth UUID, missing activation, pending/ambiguous ACK, inconsistent room/Property evidence.
- Wrong JWT client/audience/scope; browser user JWT on internal endpoint.
- Race during contract status/occupancy changes, replay/idempotence, timeout, dependency outage and malformed responses.
- Cross-service Auth + Rental E2E with exact SHA/source set and negative authorization tests.

## Phase 1 delivery boundary

The verifier, client registration, real role changes, automatic activation trigger and TENANT-to-CUSTOMER demotion are NOT implemented by this preparation PR. Keep tenant-role changes blocked. A single ended contract is insufficient to infer demotion when other active contracts may exist. Coordinate with Finance on access to a customer's own deposit receipts after promotion (BE #50 and FE #31 currently restrict those routes to CUSTOMER). Decide freshness, durable operation identity, cross-service race handling, OWNER resource authority, reason codes and receipt access before implementing or enabling the new path. A fresh read alone does not make a cross-service role change atomic. Documentation and fail-closed regression tests may merge without granting new privileges; implementation and enablement require separate joint acceptance.
