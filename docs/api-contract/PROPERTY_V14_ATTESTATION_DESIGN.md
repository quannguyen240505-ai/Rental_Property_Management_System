# Property Occupancy V14 — Atomic attestation and revocation design

Status: **DRAFT / DESIGN REVIEW ONLY — NO MUTATION APPROVED**. Owners: Thiện (Property), Sáng (Rental), Quân (SOA/go-no-go). This document contains no executable SQL, migration, service endpoint, runtime flag change or authorization to seed coverage. All operational scenarios below are NOT RUN.

## 1. Source baseline and dependencies

- Integrated dev: `49035f1932ab2abe69e747f88f15623bfa754fd2`, Auth BE #58 merged; [Backend CI #127](https://github.com/quannguyen240505-ai/Rental_Property_Management_System/actions/runs/51751272453) 5/5 SUCCESS.
- [BE #59 runbook](https://github.com/quannguyen240505-ai/Rental_Property_Management_System/pull/59), HEAD `c1a34b0aefd6754250d0ee18a1fafd1356d49b75`, review pending, contains operational inventory/fence/drain and 18 targeted scenarios.
- [BE #60 QA tooling](https://github.com/quannguyen240505-ai/Rental_Property_Management_System/pull/60), HEAD `59b9ec7e4e2bb11b9411d117f9252a1c61a98858`, draft; 64 synthetic Python tests pass and [Backend CI #130](https://github.com/quannguyen240505-ai/Rental_Property_Management_System/actions/runs/51752033377) 5/5 SUCCESS. These results prove neither a real fence nor an attestation. Review both branches and actual integrated candidate before any implementation.
- Source inspected at exact dev: property-service migration `V14__property_occupancy_coverage.sql`, `RoomLifecycleService`, `PropertyOccupancyHistoryService`, and `docs/api-contract/PROPERTY_OCCUPANCY_HISTORY.md`. Rental inventory/checkout implementation and actual deployment evidence remain Sáng's review responsibility.

## 2. Current constraints (facts, not proposed behavior)

V14 has one row per property (PK property_id, FK to properties), unique attestation_id, three string timestamp columns and state CHECK VERIFIED/REVOKED. It starts empty. There is no audit digest, epoch, approval identity, reason or revoked timestamp column. Timestamp ordering and completeness are not guaranteed by the DDL. The reader checks VERIFIED, ordered UTC times, nonblank attestation, coverage boundary and ledger consistency; a syntactically valid row alone does not prove provenance. No automatic seeding.

Lifecycle writes take the room mutex first, then query the coverage row FOR UPDATE in READ_COMMITTED. A missing row does not provide a stable mutex: an earlier writer may already have passed this step when a row is inserted. Lifecycle code does not reject a REVOKED row; this state is **not a write fence**. The reader first locks coverage FOR SHARE in REPEATABLE_READ and then reads the property and ledger. Existing coverage serializes lifecycle/history access for the relevant row but does not establish universal exclusion of room membership, import, administrative or other writers. The existing snapshot test precreates coverage.

Revocation can deny a subsequent history read (409 HISTORY_COVERAGE_INCOMPLETE) but cannot recall a response already returned, cancel an independently running delivery, undo a notification already sent, or erase durable ACKs. The actual recipient-cache/outbox/replay behavior after revocation must be confirmed by Sáng; do not assume every retry re-reads Property or that all downstream stages check revocation.

## 3. Decision proposed for review

**Choose controlled isolated QA maintenance window for first provisioning** rather than claiming a new online mutex or inventing SQL gap-lock guarantees. A separate operational control plane must close every writer ingress and direct connection path, prevent restart/failover/retry/consumer jobs, and prove drain across Property AND Rental. Keep a continuous fence through recheck, atomic commit, independent confirmation and explicit resume decision. No direct production operation or use of main MySQL port 3306; only approved isolated QA on F: with synthetic fixtures and independently verified target/account. We do not recommend changing server-global settings on a shared instance.

Online alternative (not selected): introduce a stable property-level serialization object and require every relevant writer, including membership mutations, to participate with a globally consistent lock order. This is a separate architectural change requiring proof of all paths, deadlock review, migration/design approval and regression tests. Locking a nonexistent coverage row, adding a lock to the two lifecycle methods only, or holding a coverage lock then acquiring room locks is not sufficient. Do not change current lock order in this phase.

Maintenance rule: if an operator cannot prove continuous fence or there is a shared DB/worker that cannot be isolated, **STOP**. Point-in-time snapshots, zero reported counters and matching hashes are supporting evidence, not proof by themselves. Do not probe by attempting a real mutation against unverified data.

## 4. Proposed state machine (separate approval needed)

| Current persisted state | Requested transition | Proposed result |
|---|---|---|
| Absent | First provision | VERIFIED only on approved complete evidence and confirmed commit |
| Absent | Revoke | Remain absent; fail closed, record incident; no placeholder insert |
| VERIFIED, exact same attestation and approved payload | Inspect prior ambiguous first provision | Read-only outcome classification; never automatically write or declare success without audit and fence confirmation |
| VERIFIED, different ID/payload | First provision | Conflict; no overwrite |
| VERIFIED, expected attestation ID matches | Revoke | REVOKED with same ID and original boundary/timestamps; separate approved revocation evidence |
| VERIFIED, wrong ID | Revoke | Conflict/STOP; inspect current state |
| REVOKED | Revoke same ID | No state change; inspect/journal already revoked |
| REVOKED | Re-verify / replace | Not supported by this design; separate re-attestation and audit design |

Do not delete or replace a row, upsert, silently change coverage_from, recycle an attestation ID, or backfill missing history/ACKs. Do not mutate any ledger, room, contract, Hold, checkout, outbox or financial state in the attestation transaction. Preserve V1–V14 and all other migrations unchanged.

## 5. First provisioning: proposed transaction contract (not implementation)

### 5.1 Approval bundle and preconditions

Property, Rental owners independently verify historical membership and durable ACK/checkout evidence; Quân approves the exact QA run, selected property/coverageFrom/cutover, exact source/runtime SHAs, isolated DB identity, operator identity and one unique canonical attestation ID. Require two independent initial/repeat manifests, matched observations, no unexplained gaps (legacy or empty included), immutable reference/digest of raw evidence, manifest projection fingerprints, reviewer sign-off, and fence/drain observations immediately before the attempt. Verify independent completeness and target privileges directly; offline checker output never authorizes a mutation.

Keep a restricted, durable append-only operational record outside the V14 row: run ID, action and approval reference, exact property/attestation identity, candidate SHAs, UTC times, manifest/evidence digests, operator, fence generation or unique maintenance-window reference, intended row payload, outcome and reason. External journal and DB transaction are NOT atomic together. Journal must be available before execution; if journal persistence fails after commit, maintain fence and classify outcome unknown. No passwords, JWTs or raw customer identifiers in shared PR evidence. Use synthetic identifiers only in QA.

### 5.2 Transaction and isolation proposal

- Exactly one designated, narrowly scoped operator against the approved Property QA database; independent Rental DB is read-only to its own exporter. No cross-service DB connection or distributed write transaction. Use a separate, reviewed writer capability only after approval (not the read-only exporter account). No new public API.
- Before starting, verify target, schema, account privileges, immutable approvals and continuing fence. Refuse missing/mismatched keys, stale evidence, existing coverage or unknown transaction/retry state. Reject future timestamp or a clock inconsistency; retain UTC microsecond precision, with coverageFrom <= cutoverAt <= reconciledAt <= authoritative UTC time. Require actual reviewed cutover, not an inferred earliest occupancy date.
- Proposed bounded local transaction with an exclusive lock on the stable property parent row to serialize **cooperating attestation operators**, then inspect/lock the coverage row. This is not a normal lifecycle writer lock and cannot substitute for the external fence; it is permitted only after all writer paths are proven drained. Do not acquire room locks after taking coverage. Use reviewed isolation/current-read semantics and verify exact row state. Prefer a current read for local recheck; compare against approved manifest projection within bounded transaction while fence is intact. No cross-service network call inside this transaction. Confirm Property still exists, no current coverage row, no drift and exact intended payload.
- Perform at most one first-time creation of the approved VERIFIED row, subject to property PK and unique attestation ID. The local transaction is atomic: commit the exact row or roll back on conflict/timeout/constraint/validation failure. Do not interpret a duplicate row as successful idempotent creation. Do not retry blindly. Keep bounded locks/timeout; no scheduler or worker activation.
- After commit acknowledgement, use an independent read-only observation to confirm persisted identity, boundary/state and approved payload. Recheck fence, both manifest fingerprints of the business evidence and relevant critical counters/queues. Account for the expected new coverage row separately: the unchanged-history comparison must exclude only the explicitly expected coverage transition, never ignore ledger changes. The current #60 first-provisioning checker blocks any existing coverage row; it must NOT be reused as a post-provisioning pass or modified to ignore arbitrary coverage. A separate reviewed read-only postcondition verifier is required before executing this design.

### 5.3 Concurrent operators and ambiguous outcomes

PK/unique attestation constraint is final defense for duplicate property or reused ID; cooperative operator mutex serializes local attempts only. The second operator must not update, replace or accept a different payload. On deadlock, timeout, connection drop, interrupted journal or uncertain commit: ABORT the attempt, keep writer/delivery fence, inspect persisted row in a separate read-only session with approved identity, and reconcile audit/digests. If absent, classify as not observed committed (not permission to retry); if exactly matching, require independent approval to close the record as committed; if different/revoked/unknown, incident and escalation. Never automatically retry, delete, overwrite or create a new ID on ambiguity. An apparent read-only exact match is not proof of who wrote it.

## 6. Revocation: proposed fail-closed procedure (not implementation)

Trigger examples: discovered legacy/membership gap, mismatch, uncertain attestation provenance, bypass writer, timestamp or ledger corruption, candidate drift, incident. Incident escalation must not depend on being able to re-run reconciliation. Prevent new affected recipient-resolution and delivery work (including retry or a previously materialized recipient set where possible), and drain/cancel in-flight work under approved service controls. If immediate delivery exposure exists, keep affected notification paths fenced and escalate rather than waiting for normal maintenance. Do not activate a scheduler to drain it.

Use a separately authorized, narrowly scoped Property QA operator and approved incident record containing expected property and attestation ID, reason, UTC time and evidence reference. Under reviewed bounded DB transaction obtain exclusive coverage row lock, compare exact expected attestation and VERIFIED state, then change only state to REVOKED conditional on the expected row. No new row, no deletion, no changes to original boundaries/ID or ledger. Commit or roll back. An already REVOKED matching row requires read-only confirmation, not repeated writes; missing/wrong ID/unknown causes STOP and escalation. Use the same ambiguity procedure as first provisioning.

Existing history reads holding shared coverage locks can precede revocation; revocation commit is the boundary for subsequent readers, not for already returned responses. A lifecycle writer can still proceed after revocation according to the current source, so keep external fence as needed. Do not assume a REVOKED row stops dispatch. Record independent read-only confirmation and (only after separate QA token/transport approval) verify a subsequent history request fails closed; Sáng/notification owner must prove no unsafe partial or stale recipient delivery, including replay already materialized before revoke. Prior delivered events are not automatically undone; incident remediation is a separate reviewed procedure.

## 7. Resume criteria and unresolved decisions

Do not automatically reopen writers after the first commit or revoke. Resume only after team reviews a durable postcondition record and proves the paths to reopen preserve coverage/membership invariants. Existing code serializes OCCUPY/RELEASE against coverage but other membership/direct DB/import paths need explicit exclusion or reviewed revocation policy. Maintain fencing of any unsupported paths; read-only historical and notification work stays disabled pending separate go/no-go. Production operations/reverification are outside this draft.

Review questions:
1. Quân/ops: identify the authoritative continuous operational fence (including restarts, direct DB/admin privileges and consumer delivery) and approval/journal storage; who can enforce it?
2. Sáng: Rental writer inventory, actual historical membership provenance, checkout validation, queue and retry/materialized-recipient revocation semantics. How do we prove no delivery crosses the fence?
3. Thiện: local transaction implementation choice, isolation/current-read and timeout review, exact precondition/postcondition projection including expected coverage row delta; how to prevent unsafe operator bypass? No implementation until review.
4. Quân/team: first-provisioning and revocation approvals are separate from source merge and live E2E. Re-attestation history/audit and production online fence need separate designs.

## 8. Acceptance scenarios — proposed, NOT RUN

| Case | Required expected outcome |
|---|---|
| AP01: no coverage; writer passes absent-row lookup before operator | No provisioning without independently proven continuous fence/drain; demonstrate race on isolated synthetic fixture only with separate approval |
| AP02: missing or unknown inventory/privileges/intent/legacy/empty completeness | Block, no row |
| AP03: exact approved first attempt | One exact VERIFIED row, unchanged ledger, independent postconditions |
| AP04: duplicate property / attestation ID; competing operator | One committed row at most, no overwrite; conflicting request STOP |
| AP05: fault before commit and acknowledged rollback | No new row, preserve ledger, fence stays |
| AP06: lost commit acknowledgement / audit write failure | Read-only classification, no automatic retry, fence stays |
| AP07: local or cross-service manifest drift | Block before commit or incident/revoke review after commit; no silent recalculation |
| AR01: matching VERIFIED revoke | Same ID/boundaries, state REVOKED; subsequent authorized history read 409; ledger unchanged |
| AR02: absent, already revoked, wrong ID | No new row/update or reverify; classify and escalate per state |
| AR03: concurrent reader / writer vs revoke | Existing read may finish; subsequent history fails; external fence governs writer/dispatch |
| AR04: cached recipient, queued delivery or replay across revoke | Owner proves controlled isolation/no unsafe delivery; already delivered cannot be recalled |
| AR05: post-revoke reopen/reverification | Not automatic; separate review; preserve history and original attestation evidence |

All results remain NOT RUN. Existing source/unit/IT and synthetic QA CI are not runtime acceptance. No executable provisioning/revocation or DB mutation in this draft. No scheduler or feature gate changes, no production deployment, no changes to existing migrations.
