# Property V14 QA manifest tools — Phase 1/2

**Proposed QA-only tooling. No runtime configuration, service endpoint, DB mutation, attestation provisioning, revocation or scheduler activation. Real export NOT RUN. Rental manifest schema requires Sáng's review.**

Source baseline used for the implementation: BE #57 merge `cfb44e74f5d490c67a925cc68ff492652f70b1ad`; Rental BE #44 reviewed HEAD `0541ed71c883501597394e83ad382e8c1b751f7f`. Runbook BE #59. Revalidate against actual QA candidate before invoking any export.

## Run synthetic tests (safe, no DB)

Python 3.10+ standard library, no packages, no server, no user credentials. From repository root:

```powershell
py -3 -m unittest discover -s scripts/qa/property_history -p 'test_manifest.py' -v
```

If using a Linux review environment, replace `py -3` with `python3`. The test suite uses synthetic identity values and mocked SQL-output records, not a real MySQL server.

## Phase 1: Property observation exporter

`manifest.py export-property` uses MySQL CLI with an explicit local TCP endpoint only: 127.0.0.1:3308, approved Property test schema, exact normalized F:/Rental_Workspace/Infrastructure/MySQL_QA_3308/data datadir. It does not accept a port or host override. Target identity is checked in metadata and guarded in each data SELECT. The allowed schema is rental_property_test_db or rental_property_history_qa_<lowercase alphanumeric/underscore suffix>. The user must be a separately approved non-root read-only account. The flag is an operator acknowledgement, not proof of grants/fence or approval. No credentials are stored or passed in arguments: mysql prompts locally. MySQL CLI ignores option/login-path overrides, and the subprocess clears MYSQL_PWD/MYSQL_TEST_LOGIN_FILE.

The fixed SQL runs session REPEATABLE READ, a consistent READ ONLY snapshot, guarded SELECTs, and a read-only COMMIT/end marker. It exports Property identity, current room status, raw occupancy history, raw lifecycle operation ACKs and existing coverage rows, **not** a completeness assertion. It exports all rows for this property (not only currently active), with a fail-closed 20,000-row cap per major record set and 32 MiB output cap. If a limit is reached/exceeded, change nothing; review a larger safe export method. No DML, DDL, GRANT, stored procedure or arbitrary SQL input. References: [MySQL 8.0 transaction syntax](https://dev.mysql.com/doc/refman/8.0/en/commit.html) and [client login options](https://dev.mysql.com/doc/refman/8.0/en/mysql-config-editor.html).

**Do not run export until Quân approves the isolated QA target and account, and both service owners establish freeze/drain.** The following is an example of the required argument contract, not an approved command for a real run. Use an existing evidence directory and substitute synthetic fixture UUID, actual run/candidate SHA, and reviewed UTC timestamps. Values in angle brackets are placeholders, not defaults.

```powershell
py -3 scripts/qa/property_history/manifest.py export-property `
  --mysql 'C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe' `
  --user '<approved-QA-read-only-user>' `
  --schema rental_property_test_db `
  --expected-datadir 'F:\Rental_Workspace\Infrastructure\MySQL_QA_3308\data' `
  --property-id '<fixture-property-uuid>' `
  --run-id '<approved-run-id>' `
  --candidate-sha '<actual-40-character-sha>' `
  --coverage-from '<UTC-Z-instant>' `
  --cutover-at '<UTC-Z-instant>' `
  --out 'F:\Rental_Workspace\Evidence\Property_V14_Runtime_Acceptance\property.json' `
  --confirm-qa-read-only
```

Outputs are new JSON only under the existing F:\Rental_Workspace\Evidence root on Windows; no overwrite. Raw manifest includes QA contract/tenant/room identifiers: restrict access, do not commit it to Git or paste it into a public PR. ExportedAt uses database UTC clock; exact source SHA and cutover are operator-provided and must be independently verified. No assertion that data came from all historical membership paths. Export has not been exercised with Windows mysql.exe or a live MySQL instance.

## Phase 2: Rental projection contract (proposed)

Sáng exports independently from Rental's own evidence using a separate read-only account in the approved freeze window; this tool **does not** connect to Rental DB. Use identical qaRunId, propertyId, coverageFrom, cutoverAt; each service provides its actual candidate SHA and snapshot UTC extractedAt. Canonical lowercase UUIDs and UTC ISO instant Z, max six fractional digits; no timestamp rounding or date fallbacks.

```json
{
  "schemaVersion": 1,
  "service": "Rental",
  "qaRunId": "qa-synthetic",
  "candidateSha": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
  "propertyId": "00000000-0000-0000-0000-000000000001",
  "coverageFrom": "2026-01-02T00:00:00Z",
  "cutoverAt": "2026-01-03T00:00:00Z",
  "extractedAt": "2026-01-03T00:01:00Z",
  "observationOnly": true,
  "blockingFindings": [],
  "occupancies": [
    {
      "propertyId": "00000000-0000-0000-0000-000000000001",
      "roomId": "00000000-0000-0000-0000-000000000002",
      "contractId": "00000000-0000-0000-0000-000000000003",
      "occupancyId": "00000000-0000-0000-0000-000000000004",
      "tenantUserId": "00000000-0000-0000-0000-000000000005",
      "holdId": "00000000-0000-0000-0000-000000000006",
      "occupiedAt": "2026-01-02T01:00:00.123456Z",
      "releasedAt": "2026-01-02T05:00:00.123456Z",
      "contractStatus": "ENDED",
      "activationStatus": "ACKNOWLEDGED",
      "occupyOperationId": "00000000-0000-0000-0000-000000000007",
      "releaseStatus": "ACKNOWLEDGED",
      "releaseOperationId": "00000000-0000-0000-0000-000000000008",
      "hasCheckout": true,
      "handedOverAt": "2026-01-02T03:00:00.123456Z"
    }
  ]
}
```

Projection requirements:
- Property ID / room / contract / occupancy / tenant Auth user UUID / optional hold ID derive from durable source evidence, not guessed from current room membership. Check both activation intent and contract identity.
- occupiedAt must be persisted OCCUPY ACK appliedAt, releasedAt persisted RELEASE ACK appliedAt or null. Operation IDs come from durable intents, not generated. Release operation ID/status null means no known release intent, not ACK.
- hasCheckout reflects presence of actual checkout row; preserve handedOverAt null for legacy. Business handover is not release ACK or checkoutDate.
- Include relevant closed and open occupancies, including occupancy beginning before coverageFrom but continuing through it; release exactly at coverageFrom retains ACK integrity. Prior closed history is not required for cross-service match if release is strictly before coverageFrom.
- Report all discovered unresolved intents, legacy or other gaps, including contracts potentially relevant but lacking enough evidence to project an occupancy, as blockingFindings (code-only strings). Do not omit unknown rows silently. An empty blockingFindings array is not proof that the universe was complete.
- This proposed projection intentionally blocks unsettled activation or release, including ENDED with no RELEASE ACK. Runtime Rental may accept specific pending evidence during normal processing; strict dry-run freeze preflight is not a change to runtime behavior. Any valid unresolved business case needs separate owner disposition before provisioning, not a fabricated ACK or omitted row.

## Offline checker

```powershell
py -3 scripts/qa/property_history/manifest.py check --diagnostic `
  --property 'F:\Rental_Workspace\Evidence\Property_V14_Runtime_Acceptance\property.json' `
  --rental 'F:\Rental_Workspace\Evidence\Property_V14_Runtime_Acceptance\rental.json'
```

No DB or network connection. Compares metadata, identity, both occupancy sets, ACK cardinality/identity/timestamp, microseconds, operation IDs, room status/open occupancy, duplicate IDs, overlap, existing coverage, checkout evidence, post-cutover writes and reported blockers. Matching JSON copies may still hide identical omissions. Any legacy gap, unknown membership or incomplete evidence remains outside automatic approval.

Legacy diagnostic exit 0 means DIAGNOSTIC_MATCHED_OBSERVATIONS only; acceptance=NOT_ACCEPTED. Exit 2 means malformed/unsafe input, discrepancy, or export failure. Report lists code/count and input SHA256, not raw identities. Every successful comparison includes attestation=NOT_AUTHORIZED and mandatoryUnverified: historical membership completeness, all writer fence/drain, snapshot provenance/no drift, candidate/operator approval. No output is a token or authorization to provision, including an empty matched manifest.

## Review/testing

- Thiện: source/schema, read-only exporter guard, test on isolated QA only with approval.
- Sáng: review Rental manifest projection, activation/release ACK, contract/checkout evidence, actual exporter and completeness/disposition.
- Quân: review QA fence, scope/candidate/approval, separate atomic provisioning/revocation phase. No coverage write in this change.
- Known limitations: no deployed writer inventory, no cross-service snapshot coordination, no historical membership completeness proof, no verified account privileges, no live MySQL/Windows CLI run, no live E2E. No automatic use of this report by any runtime service.


## Phase 3: Offline freeze/drain evidence consistency review

`freeze_drain.py` is a **read-only dry-run** of the evidence contract, not a fence implementation, DB observer, privilege audit, signing tool or runtime approval. It never starts/stops services, calls endpoints, connects to MySQL/RabbitMQ, creates coverage, revokes, or toggles a gate. Do not run live probes merely to populate the descriptor. Actual Property/Rental writer inventory and evidence capture require owner review and an approved isolated QA window.

Run both synthetic suites (Python 3.10+, no services):

```powershell
py -3 -m unittest discover -s scripts/qa/property_history -p 'test_*.py' -v
```

Legacy diagnostic only (v2 descriptor; no acceptance):

```powershell
py -3 scripts/qa/property_history/freeze_drain.py --bundle 'F:\Rental_Workspace\Evidence\Property_V14_Runtime_Acceptance_<runId>' --descriptor descriptor.json --diagnostic
```

Descriptor v3 contract (v2 is diagnostic only) (all evidence files are flat, existing files in the bundle; no external paths; no actual secrets or personal data in review artifacts):

| Field | Required content |
|---|---|
| schemaVersion, qaRunId, propertyId | 3; approved run ID; canonical synthetic fixture UUID |
| candidateShas | Property, Rental, Auth keys with exact 40-hex reviewed SHAs; compare separately against deployment and CI |
| coverageFrom, cutoverAt, fenceStartedAt | UTC Z, microsecond precision or less |
| artifacts | Filename → SHA256 of exact bytes (64 lowercase hex); include all referenced files; maximum 256 files, 32 MiB each; descriptor not included |
| inventory | Property and Rental entries, each with writerIds (unique IDs) and reviewEvidence (nonempty artifact filename array) |
| phases | before and after; each contains observedAt, binding (flat artifact filename), and services (Property and Rental), as specified below |

Property writer IDs must include W01–W19 and B01–B07 from BE #59, plus any discovered paths. Rental inventory IDs must be provided independently by Sáng and include H01–H15 and B01–B12 from his reviewed BE #59 findings, plus newly discovered paths. IDs are service-qualified (Property B01 is not Rental B01). For each phase and service, provide:

- writerObservations: object keyed by **every** inventory ID, each value containing outcome=BLOCKED_OR_ISOLATED and evidence (nonempty array of artifact filenames). Evidence must identify real instances, bypass paths, workers and authorization, not just a disabled UI or invalid auth test.
- drainCounters: exactly activeWriteTransactions, writeCapableSessions, unresolvedIntents, inFlightJobs, activeLeases, unaccountedWriters, inFlightHttpRequestsOrResponses, pendingAckHandlers, unresolvedSnapshotOrDeliveryWork. The last three explicitly cover cross-transaction transport responses, not-yet-committed local ACK handlers, and unresolved queued/materialized recipient or broker delivery work. A retained, demonstrably isolated item with reviewed disposition is not counted as unresolved; never infer zero from a disabled scheduler or an empty transaction view. Each must be integer zero; missing/unknown is BLOCKED. These are owner-reported observations, not derived automatically from logs; drain evidence must support visibility and scope.
- drainEvidence: nonempty array of filenames supporting that phase's counters and deployment observations; initial and final drain evidence filenames must be distinct per service. Retain DB session/transaction visibility, privilege scope, queue/lease/intent disposition, restart exclusion and writer inventory; do not log passwords/tokens.
- manifest: filename of that service's independent schemaVersion 1 manifest. The before phase describes the first fence/drain observation **before cutover**, paired with the first snapshot **after cutover**. The after phase describes the final observation **after** both repeat snapshots. Keep the actual fence continuously in place throughout. Both initial exports must precede both repeat exports.

The checker verifies descriptor metadata, observed time ordering, artifact byte digests, inventory coverage, zero reported counters, candidate/run/fixture binding, two successful independent reconciliation comparisons and unchanged projection fingerprints across repeated observations (all manifest fields except extractedAt; stable array ordering required). It rejects missing/mismatched artifacts, unexplained writers and reported pending work. An unchanged fingerprint cannot detect a write followed by a rollback/reversal or missing historical evidence; before/after counters cannot prove continuous exclusion. Hashes do not authenticate authors or validate the contents of operational logs. Review raw evidence and independent completeness/visibility with service owners. **An invented descriptor with matching synthetic hashes can pass consistency checking; it still cannot authorize anything.**

Exit 0 = CONSISTENT_OBSERVATIONS only; exit 2 = BLOCKED. Output always leaves runtimeFence and attestation unverified/not authorized. No machine-generated approval or provisioning token. Synthetic tests include a matching bundle, missing writer, unknown/nonzero drain, altered artifacts, path escape, wrong candidate, mismatched/tampered projections, drift even when both comparisons match, invalid chronology and extra/unobserved writer. Real evidence capture, Windows execution, integrated runtime and live E2E remain NOT RUN. Atomic provisioning/revocation remain a separate review.

## Phase 4: Offline postcondition observation (proposed BE #61 design; review pending)

`postcondition.py` is a **separate read-only checker** for captured before/after artifacts, not an implementation of first provision or revoke. It does not connect to MySQL, read real data unless explicitly pointed to existing files, create a coverage row, change state, verify authorization, or grant permission to run a mutation. Do not execute runtime operations to obtain examples. BE #61 remains a separate design review.

The expected transition descriptor contains exactly:
- schemaVersion = 2 for FIRST_PROVISION; 1 for independent REVOKE, action = FIRST_PROVISION or REVOKE, qaRunId, canonical propertyId, attemptedAt (reported UTC Z instant between initial and final observations).
- expectedCoverage = exact intended final six-field V14 row: propertyId, coverageFrom, cutoverAt, reconciledAt, attestationId (canonical UUID), state. FIRST_PROVISION requires VERIFIED; REVOKE requires REVOKED and unchanged original ID and timestamps.
- beforeSha256 = exact raw-byte SHA256 map keyed by propertyBefore and (only for FIRST_PROVISION) rentalBefore. Digest binding is not a signature or approval. Descriptor and snapshots must come from independently reviewed, restricted evidence.

Legacy FIRST_PROVISION diagnostic only; descriptor v1 (placeholders are existing file paths):

```powershell
py -3 scripts/qa/property_history/postcondition.py --diagnostic --expected '<expected-transition.json>' --property-before '<property-before.json>' --property-after '<property-after.json>' --rental-before '<rental-before.json>' --rental-after '<rental-after.json>'
```

For REVOKE use its v1 descriptor, omit --diagnostic and both Rental arguments: only the Property coverage transition and unchanged Property projection are checked; downstream safety must be separately reviewed. An existing inconsistent business ledger is not in itself a reason for this observation checker to require successful reconciliation before revocation. A malformed or missing original coverage row may block this checker; that is not an instruction to delay a safety incident response. Maintain the approved fence and escalate. No support for re-attestation, missing-row revoke, or claiming a new transition when already revoked.

First provision checks the original empty coverage and clean initial reconciliation, exact intended final row, unchanged complete **observed** Property/Rental projections (conservative exact order/representation), and final reconciliation with only the separately verified expected coverage delta removed for purposes of business projection comparison. It does not weaken the existing first-provision checker or suppress ledger fields. Revocation checks the exact original VERIFIED row and same row REVOKED, plus unchanged Property observed business snapshot. Both actions validate the QA Property target, same run and identity, initial artifact hashes, UTC observation ordering and exact coverage boundaries. No assumption that snapshot metadata proves actual DB provenance.

Exit 0 = EXPECTED_TRANSITION_OBSERVED only; exit 2 = BLOCKED. Output always declares attestation NOT_AUTHORIZED, runtimeFence NOT_VERIFIED, and on a matching transition commitProvenance and deliverySafety NOT_VERIFIED. Hashes and matching observations cannot establish the actual author/commit, continuous absence of transient writes, historical completeness, approval, delivery state or safe resume. Do not use this as a mutation token or as sole incident resolution. On any discrepancy, keep the fence and escalate to the approved owners. All real executions remain NOT RUN; tests use synthetic snapshots only.

## Rental review alignment (Sáng, BE #59 comment 8060691503)

Source review inventory: Rental H01–H15/B01–B12, Property W01–W19/B01–B07. Descriptor v3 explicitly requires both inventories and additional drain counters. A DB-only drain is insufficient: Rental activation can persist PENDING before outbound client checks, H15 Finance Completion persists RELEASE intent independent of scheduler, and local ACK can arrive after Property commit. Both owners must demonstrate disposition across those boundaries. Recipient lookup returned before revoke can still reach snapshot complete while the lease is valid; fence/drain or approved isolation of delivery work is required. Offline checks neither enforce nor prove those controls.

The Rental raw manifest specification is **not** a drop-in replacement for the current v1 normalized projection accepted by this checker. Raw evidence proposed by Sáng has service=rental-service, contracts, activations, checkouts, financeCompletions, releases, historicalMembershipEvidence, exceptions/completeness and provenance metadata. Keep that independent original artifact and digest; a separately reviewed deterministic projection into service=Rental / occupancies / blockingFindings is needed. Do not just rename service, discard exceptions, infer property from the current room or create synthetic ACKs. The normalized occupancy and operation IDs/times must come from durable evidence; checkout date is local billing date, handedOverAt is UTC actual handover. PENDING/AWAITING with uncertain outcome, legacy, unmapped scope and incomplete verified-empty evidence remain blockers until disposition is reviewed. The current precheck deliberately rejects unresolved pending even where runtime resolver can read a valid PENDING case. The adapter added below handles only the reviewed synthetic raw envelope. No real Rental export, independent historical universe proof, QA3307/3308 live test or production mutation is delivered by this update.

Sáng's checkout BE #62 fixes future local dates while preserving actual UTC handover; still requires review, merge and integrated candidate CI. Verify Rental ACK JDBC Timestamp round-trip independently against Property UTC microseconds; checkout unit/timezone tests do not prove this. P01/P03/E02 latch and positive empty-proof scenarios remain NOT RUN.


## BE #60 synthetic provenance acceptance (contract v0.2)

This is an **offline synthetic-only** checker. No production schema/exporter, historical census, actual UTC DB round-trip, runtime fence/drain, role promotion, Finance integration acceptance, VERIFIED provisioning or live E2E is established by this code. All positive results are observation-only. The read-only Property exporter above is unchanged.

Binding schema v1 is the approved `BE60_Provenance_Binding_v1_Proposal.schema.json` (SHA256 `c83c7832dcdb5720efcef8920d5ca52a6d46690a942e472581ab2cbd163eebfa`). Exact schema definitions and observed synthetic inventory are embedded as data in `manifest.py` for the stdlib checker, not a new repository file. Normalized v1 and mapping `rental-v14-projection-review-v1` are unchanged. The reviewed CSV, field inventory, transformation specification and source members are checked against the exact original handoff ZIP (SHA256 `7b56c256b7854189662588445ec76cc5fb59d93af7bab7de72efe15a660de6c7`); it is not copied into Git. The archive is supplied by the reviewer outside the source tree. Test-created anchors are explicitly simulated; they are not reviewer authorization or runtime census evidence.

The independent review owner supplies expected anchor SHA256 and expected checker candidate out of band, not from the submitted binding or descriptor. The `BE60_REVIEW_ANCHOR` document binds context, raw and Property bytes, scope decisions/proof refs, mapping pins and original archive/member or derivative parent. `BE60_PROVENANCE_BINDING` binds the same context/pins plus projected bytes, fingerprint, all counts, trace and findings. `--anchor-sha256` is the external expected digest; do not calculate it from an untrusted submitted anchor to make a failed run pass. SHA256 pins compare exact bytes; they are not a signature or authentication mechanism. Independent reviewer distribution and approvals remain operational responsibilities.

The shared validator reads bounded files once, rejects unknown shape/invalid types, checks raw digest before raw decode, verifies archive/member and mapping, reconstructs both views, compares exact Rental bytes and fingerprint, then checks multiplicity, source labels, per-occurrence raw key/digest, exact independently reconstructed link graph, causal/identity and scope decision proof refs. No unknown/outside-conversion is inferred: current synthetic scope-only support is deliberately limited to Property property/room census with reviewed proof; all other unresolved/unmapped scope decisions block. `FULL_TUPLE_LINKED` denotes the exact reconstructed graph link, not a runtime attestation. Blocked finding codes are preserved; F17 = `RAW_SHA256_MISMATCH`; F18 = `ANOMALY_NOT_CARRIED_FORWARD:ORPHAN_RENTAL_CHECKOUT` even after projection rehash. Both exit 2, with no success report. An unchanged rejected projection may still preserve correct underlying findings.

Synthetic CLI acceptance (Linux example; placeholders are independently reviewed values):

```sh
python3 -B scripts/qa/property_history/manifest.py check --bundle '<bundle>' --binding binding.json --anchor-sha256 '<trusted-anchor-sha256>' --checker-candidate '<reviewed-checker-sha>' --review-archive '<original-handoff-zip>'
```

Freeze v3 uses independent before/after binding artifacts in the descriptor registry (including scope proof artifacts). The independent trusted pins are not in that registry:

```sh
python3 -B scripts/qa/property_history/freeze_drain.py --bundle '<bundle>' --descriptor descriptor.json --before-anchor-sha256 '<trusted-before-sha>' --after-anchor-sha256 '<trusted-after-sha>' --checker-candidate '<reviewed-checker-sha>' --review-archive '<original-handoff-zip>'
```

First-provision v2 adds `beforeBinding` (name/sha256) to the exact expected descriptor. Independently sealed after receipt v1 contains exactly schemaVersion, action=FIRST_PROVISION_AFTER_RECEIPT, expectedDescriptorSha256, afterBinding (name/sha256), afterSha256 (propertyAfter/rentalAfter). Seal after capture, distribute its exact digest independently and bind exact before intent, after artifacts, run/property/window/candidate and phase. The after coverage row is validated against the expected row before the derived business-only view excludes it. Stale/cross-context receipts and phase reuse are rejected; identical offline reruns can be reproduced because this stateless checker does not maintain a consumed-receipt registry. Do not treat this as runtime anti-replay or commit authorization. REVOKE remains independent v1 observation.

```sh
python3 -B scripts/qa/property_history/postcondition.py --bundle '<bundle>' --expected expected.json --expected-sha256 '<trusted-expected-sha>' --after-receipt receipt.json --after-receipt-sha256 '<trusted-after-receipt-sha>' --before-anchor-sha256 '<trusted-before-anchor-sha>' --after-anchor-sha256 '<trusted-after-anchor-sha>' --checker-candidate '<reviewed-checker-sha>' --review-archive '<original-handoff-zip>'
```

Regression command, using the exact original external synthetic review ZIP:

```sh
BE60_REVIEW_ARCHIVE='<original-handoff-zip>' python3 -B -m unittest discover -s scripts/qa/property_history -p 'test_*.py' -v
```

Without `BE60_REVIEW_ARCHIVE`, the archive-dependent scenario classes are reported skipped, not PASS. The existing root `scripts/qa` CI discovery does not discover these nested tests. Full nested CI requires an approved workflow change and an authorized way to supply the pinned archive to CI. Neither is smuggled into the seven-file change. Local synthetic results do not stand in for that CI evidence, targeted Rental–Billing compatibility or live E2E.
