# Auth role transition: revocation and concurrency review

Baseline: backend dev fbd57766c9d3d709e3f8e257f4c1cf3b91a1bbd9 (BE #51 and #41 merged). This is a source review and regression proposal, not a deployed change.

## Verified source behavior

| Component | Source path relative to module | Protected user token behavior |
|---|---|---|
| Auth | config/SecurityConfig.java; service/TokenIntrospectionService.java | Checks signature, issuer, expiry, current DB status, exact role and tokenVersion. Introspection uses this decoder. |
| Gateway | AuthIntrospectionAuthenticationManager.java; GatewaySecurityConfig.java | Calls Auth on bearer authentication, no session context persistence, inactive returns 401, Auth failure returns 503. |
| Property | auth/AuthIntrospectionClient.java; auth/PropertyApiSecurityConfig.java; auth/PropertyApiSecurityInterceptor.java | Calls Auth for protected MVC routes, inactive returns 401, dependency failure returns 503. Public catalog remains public. |
| Notification | security/AuthIntrospectionClient.java; security/NotificationAuthFilter.java | Calls Auth on protected requests, inactive returns 401, dependency failure returns 503. |

Rental #44 and Finance #50 candidate sources were reviewed separately; do not treat their source as merged. All listed adapters use Auth as authority, but deployment-level stale-token rejection remains to be tested. Public endpoints and requests already authorized before revocation are not equivalent to a new protected request after commit. Keep LEGACY/TRANSITION compatibility until all workload introspection adapters are migrated and tested; do not switch WORKLOAD_ONLY here.

## Concurrency hazard

AppUser currently has no JPA optimistic version. Role changes, status changes, password rotation/reset, logout-all, profile edits and Google linking can update the same row. Two transactions may read the same account snapshot and overwrite one another; a role-only lock would not cover other writers. TokenVersion is an authorization epoch, not a general row concurrency guard. A stale write must never restore an old role/status/password or decrease/reuse the authorization epoch.

## Proposed implementation (not in this PR)

- Evaluate an independent JPA @Version column plus coordinated schema migration; confirm actual DB version and migration mechanism before implementation. Map optimistic conflicts to 409, never blindly retry a stale role decision.
- Keep role mutation, tokenVersion increment and RoleChangeLog atomic. Existing employment transitions must retain their behavior. A rejected verification leaves all three unchanged.
- Do not hold the Auth row transaction open during remote Rental verification. Read expected target identity/state, obtain authoritative evidence, then recheck local state/version at commit. This prevents local lost updates but does not make Rental and Auth atomic. Agree evidence freshness, contract lifecycle/version fencing or compensating policy with Rental before granting.
- Owner-only endpoint is the phase-one entry point. Use a durable operation identity bound to actor, target, intended transition and verified contract/evidence; duplicate success must not create another audit row or increment tokenVersion. Different intent under the same key must conflict. Do not treat any arbitrary request for an existing role as a verified replay.
- Do not grant TENANT using caller-supplied confirmation, and leave both tenant role transitions blocked while manual confirmation is disabled. Do not implement automatic trigger/demotion or change Finance access until contract acceptance.
- Test concurrent role/role, role/status, role/password-reset, role/logout, role/profile and role/Google-link operations against an isolated MySQL schema. Ensure no lost state, monotonic tokenVersion, no partial audit and no old token becoming valid again. Check rollback and duplicate operation behavior.

## Regression included here

Extend UserManagementIntegrationTest with real Auth JWT issuance and introspection across CUSTOMER -> STAFF -> CUSTOMER, verifying the original CUSTOMER token does not revive when the role returns to CUSTOMER. Confirm an unverified TENANT request leaves version, audit count and the fresh token unchanged. This exercises the existing permitted employment transitions, not real TENANT promotion or live downstream HTTP.

## Acceptance still required

Use a shared exact-SHA QA source set; exercise protected routes in Gateway, Property, Notification, Rental, Billing and Payment with old and newly issued tokens, including unavailable Auth and role/identity authorization. Test the final verifier and concurrent updates after implementation. No runtime, credential, schema or privilege change is introduced by this review.
