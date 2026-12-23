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

Auth must independently authenticate and authorize the initiating operation **before calling Rental**. The exact initiator/approval policy (OWNER, STAFF or automatic activation) is **not decided** here. No authorization may be inferred solely from the workload token or user-supplied identifiers.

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
- `401`: invalid/missing workload token.
- `403`: wrong audience/client/scope.
- `409`: conflict, ambiguous or incomplete authoritative evidence.
- `503`: dependent service/storage unavailable or timeout.

Any `409`, `503`, network timeout or unexpected response is **NOT ELIGIBLE** for role issuance. No silent fallback to contract status alone.

## Required Auth checks

- Verify initiating user/process authority based on an explicitly approved role-grant policy.
- Verify request/response correlation: returned `targetUserId` and `contractId` must match requested values and authoritative tenant identity.
- Prevent TOCTOU: define freshness/revalidation policy and a single authoritative commit point before changing role; any source version drift must deny/retry verification.
- Make role transition idempotent. Define whether TENANT is added or replaces CUSTOMER, and how existing roles and active sessions behave.
- Revoke/invalidate or explicitly refresh old authorization tokens after role transition; a stale token must not be silently treated as upgraded.
- Emit audit evidence without leaking workload or user credentials.

## Contract test/acceptance checklist

- Eligible ACTIVE contract with matched tenant identity and acknowledged OCCUPY evidence.
- Contract DRAFT/ENDED, missing or mismatched profile/Auth UUID, missing activation, pending/ambiguous ACK, inconsistent room/Property evidence.
- Wrong JWT client/audience/scope; browser user JWT on internal endpoint.
- Race during contract status/occupancy changes, replay/idempotence, timeout, dependency outage and malformed responses.
- Cross-service Auth + Rental E2E with exact SHA/source set and negative authorization tests.

Open decisions: initiator policy; precise occupancy evidence criteria and freshness/version proof; reason-code names; whether repeat verification should return deterministic success; token/session refresh policy. **No merge or role transition until all are decided.**
