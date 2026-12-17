# Finance Integration QA Evidence

Date: 2026-12-16
Owner: Bui Minh Quoc
Environment: Isolated local Finance QA

## 1. Source checkpoints

- Finance BE: 133215e411f21fde9926d13605ebad1adb8b0075
- Auth: 5398bf719caaf62bfaf62e775b5d67b97280267c
- Rental: 202fe0e4a6e05e153662f9cc80b280285ec1f6a2
- Property: 2de6baa571502149dcb430fd2e0b71e4d6771033
- Gateway: 133215e411f21fde9926d13605ebad1adb8b0075
- FE base: 3c9beda369f0d8ef9d79289f4499fd68a642c3a9
- FE responsive patch checkpoint: f868bf4c985ea478f1effa554c560255b7eb971b

Source SHAs are recorded from the QA worktrees.
This is a multi-checkpoint integration environment.

## 2. MySQL migration - QA01

Previously recorded successful QA result:
- Billing fresh: V21
- Billing upgrade: V16 to V21
- Payment fresh: V9
- Payment upgrade: V8 to V9
- SQL smoke: 4/4 PASS

Confirmed migration result: 4/4 PASS in qa01-03281e5c1452. Two failed runs are retained for traceability.

### Migration log verification

#### qa01-00f8e80a371a

- billing-migration.log
  - Tests run: 2, Failures: 0, Errors: 2, Skipped: 0
  - BUILD FAILURE

- payment-migration.log
  - Tests run: 2, Failures: 0, Errors: 2, Skipped: 0
  - BUILD FAILURE

#### qa01-03281e5c1452

- billing-migration.log
  - Tests run: 2, Failures: 0, Errors: 0, Skipped: 0
  - BUILD SUCCESS

- payment-migration.log
  - Tests run: 2, Failures: 0, Errors: 0, Skipped: 0
  - BUILD SUCCESS

#### qa01-5f11d28a0957

- billing-migration.log
  - Tests run: 2, Failures: 0, Errors: 2, Skipped: 0
  - BUILD FAILURE

- payment-migration.log
  - Tests run: 2, Failures: 0, Errors: 2, Skipped: 0
  - BUILD FAILURE

## 3. Finance and Rental verification - QA02

Runtime logs and settlement schema evidence are available.
Surefire reports were not found in the QA02 source worktrees.
Exact Finance and Rental verification totals remain unverified.

Historical Billing console result: 207 tests passed,
0 failures, 0 errors, 0 skipped.

This historical result is not a substitute for QA02 live
integration verification or full backend regression evidence.

## 4. Settlement E2E evidence

- QA03: Refund settlement evidence available.
- QA04: Additional collection, 9/9 groups PASS.
- QA05: Exact deposit settlement evidence available.
- QA06: No-deposit settlement evidence available.
- QA07: Cancellation and payment fence evidence available.
- QA08: Staff custody and reconciliation evidence available.
- QA09: Concurrency evidence available.
- QA10: Recovery and premature completion protection PASS.
- QA11: Frontend settlement E2E PASS.
  Contract ENDED; Room AVAILABLE.

Raw evidence remains in the isolated local QA directory.
Artifact presence alone is not treated as a PASS result.

### Settlement database audit results

Verified from saved QA database-audit.txt artifacts:

| Scenario | Observed database result |
|---|---|
| QA04 Additional | Invoice PAID; 1 payment; release ACKNOWLEDGED |
| QA05 Exact | Invoice PAID; 0 payments; release ACKNOWLEDGED |
| QA06 No deposit | Invoice PAID; 1 payment; 0 holds; release ACKNOWLEDGED |
| QA07 Cancellation | 0 ledgers; 0 payments; 1 fence; 0 completions; 0 room releases |
| QA08 Staff custody | 1 handover; 0 ledgers; 0 payments; 0 room releases |
| QA09 Concurrency | 1 payment; 1 completion; 1 room release |
| QA10 Recovery | 1 payment; 1 completion; 1 room release |

Database audit evidence supports all seven recorded scenarios.
QA08 represents custody control, not completed settlement.

QA09 and QA10 show no duplicate payment, completion,
or room release in the recorded final database state.


## 5. Frontend verification

- Header focused tests: 14/14 PASS.
- Full Angular regression: PASS.
- Production build: PASS.
- Git diff check: PASS.
- Header overflow at 1265px: 84px before, 0px after.
- Final responsive matrix: pending.
- Completed settlement label: browser verification pending.

## 6. Gateway verification - QA12

- Gateway build: SUCCESS.
- Gateway Maven tests: not executed in this build.
- Actuator health: UP.
- Public route: HTTP 200.
- Protected route without token: HTTP 401.
- Invalid token: HTTP 401.
- OWNER login: PASS.
- Finance debt API via Gateway: HTTP 200.
- Direct Billing debt API: HTTP 200.
- Gateway and direct response comparison: PASS.
- Browser OWNER login through Gateway proxy: PASS.

Gateway QA uses static service routes, not Eureka discovery.

## 7. Outstanding verification

- Finance write E2E through Gateway: NOT RUN.
- Eureka discovery: NOT RUN.
- RabbitMQ live notification: BLOCKED, broker unavailable.
- Final browser Finance pages and responsive QA: pending.
- FE responsive patch committed at f868bf4c985ea478f1effa554c560255b7eb971b.
- Integration into dev: pending.

## 8. Security and scope

No credentials, private keys, tokens, database dumps,
raw API payloads or runtime directories are included.

No new business features were introduced.
No dev merge has been performed.

## 9. Migration failure root cause

- qa01-00f8e80a371a: MySQL authentication denied for finance_runtime. Billing and Payment each reported 2 errors.
- qa01-5f11d28a0957: MySQL database authorization denied for the isolated fresh and upgrade schemas. Billing and Payment each reported 2 errors.
- qa01-03281e5c1452: Billing 2/2 PASS and Payment 2/2 PASS. Zero failures, errors or skipped tests.
- Both unsuccessful runs failed at database access, before migration execution. The exact credential misconfiguration was not established.


## 10. Finance unit regression - 2026-12-17

- Tested SHA: 133215e411f21fde9926d13605ebad1adb8b0075
- Clean Billing regression: 207/207 PASS.
- Clean Payment regression: 136/136 PASS.
- Total: 343/343 PASS.
- Failures: 0.
- Errors: 0.
- Skipped: 0.
- Maven BUILD SUCCESS.
- Duration: 1 minute 43 seconds.
- Two historical InvoiceService NullPointerException errors no longer reproduced.
- MySQL integration tests are outside this result.


## 11. Targeted MySQL integration - 2026-12-18

Tested Finance SHA: 133215e411f21fde9926d13605ebad1adb8b0075

Environment:
- MySQL 8.0.46, isolated port 34780.
- Fresh schema: rental_billing_it_20261218002520.
- Binary logging disabled on the isolated QA instance.
- Billing migrations applied successfully through V21.

Results:
- InvoicePaymentCollectionVerificationMySqlIT: 19/19 PASS.
- ManualInvoicePaymentMySqlIT: 13/13 PASS.
- NotificationOutboxMySqlIT: 6/6 PASS.
- Total targeted integration: 38/38 PASS.
- Failures: 0; Errors: 0; Skipped: 0.
- Maven BUILD SUCCESS; exit code 0.
- Duration: 53.818 seconds.

All eight historical Billing failures were no longer
reproduced in the new unit and targeted integration runs.

Historical trigger errors were associated with MySQL
binary logging and insufficient trigger creation privileges.

Notification Outbox passed on a fresh isolated schema.
The exact cause of its earlier assertion failures remains
unconfirmed.

Combined Finance regression:
- Billing unit: 207/207.
- Payment unit: 136/136.
- Targeted Billing MySQL integration: 38/38.
- Total: 381/381 PASS.

This does not represent full backend integration regression.
RabbitMQ live delivery is not covered by this result.

Local evidence:
billing-mysql-it-20261218002520.log
finance-unit-regression-20261217.log



## 12. Payment workload security and live Finance verification - 2026-12-18

### Tested checkpoints

- Billing: 133215e411f21fde9926d13605ebad1adb8b0075
- Payment: same base SHA plus the QA14 security patch.
- Rental: b97645211b22290c5e0b757dbde84a40ff85bc0a
- Auth: 5398bf719caaf62bfaf62e775b5d67b97280267c
- Property: 2de6baa571502149dcb430fd2e0b71e4d6771033
- MySQL: isolated instance, port 34780.

### Security defect and fix

Initial live Finance verification: 15/16 PASS.

Payment returned HTTP 403 instead of HTTP 401 when
the workload bearer token was missing.

Root cause: the internal settlement SecurityFilterChain
did not configure an explicit authentication entry point.

The fix adds BearerTokenAuthenticationEntryPoint without
changing authorization rules or financial business logic.

RED: reproduced expected HTTP 401 versus actual HTTP 403.
GREEN: three new HTTP security regression tests passed.

### Updated regression

- Billing unit: 207/207 PASS.
- Payment clean unit regression after patch: 139/139 PASS.
- Targeted Billing MySQL integration: 38/38 PASS.
- Combined scoped regression: 384/384 PASS.
- Failures: 0; Errors: 0; Skipped: 0.
- Patched Payment package: BUILD SUCCESS.

### Live Finance verification

- Business verification: 5/5 PASS.
- Security and negative verification: 13/13 PASS.
- Total: 18/18 PASS.
- Payment listener and tested JAR verified.
- Payment runtime stable throughout verification.
- Missing/invalid token and wrong audience return 401.
- Valid workload token with insufficient permissions returns 403.
- Completed settlement, ended contract, deposit balance
  and receipt customer identity verified.

Evidence: QA14_FINANCE_VERIFICATION_2026-12-18.json

Payment JAR SHA256:
2885387348A97DD59BB189E2272881F7EAF52CCF852C1022379BF68CD1B2C996

### Remaining acceptance gates

- Fresh Settlement Write E2E on the updated Rental checkpoint.
- Finance write operations through Gateway.
- Eureka discovery.
- RabbitMQ live notification delivery.
- Final integrated regression and CI.

The live verification above is read-only and uses an existing
completed QA settlement. It does not replace fresh write E2E.

No production or shared database changes.
No dev merge.
## 13. Fresh Settlement Write E2E - 2026-12-18

QA15: 9/9 groups PASS using a fresh synthetic Additional Payment fixture on isolated MySQL port 34780. Rental b97645211b22290c5e0b757dbde84a40ff85bc0a; Billing 133215e411f21fde9926d13605ebad1adb8b0075; Payment same base plus verified QA14 security patch. Auth 5398bf719caaf62bfaf62e775b5d67b97280267c; Property 2de6baa571502149dcb430fd2e0b71e4d6771033.

- Preview, approval/hold, apply while additional is pending: PASS.
- Premature completion and incorrect amount rejection: PASS.
- Additional confirmation, ledger, completion and their replays: PASS.
- Final invoice PAID 800000/800000 VND; exactly one additional payment of 500000 VND; ledger 3 rows; applications 2 rows totaling 800000 VND.
- Settlement COMPLETED; contract ENDED; release ACKNOWLEDGED; room AVAILABLE.
- One matching settlement-completed outbox record; RabbitMQ delivery NOT RUN.
- Synthetic fixture seeds verified occupancy; it is not a fresh Occupy/activation E2E.
- Direct service ports; Gateway/Eureka are separate acceptance gates.

Evidence: QA15_SETTLEMENT_WRITE_2026-12-18.json

## 14. Static Gateway Settlement Write - 2026-12-18

QA16: 9/9 groups PASS, Gateway authentication smoke 3/3 PASS. Direct and Gateway OWNER login matched. Fresh synthetic Additional Payment scenario through static routes at 18080; service checkpoints unchanged from QA15 and Payment QA14 patch. Gateway SHA 133215e411f21fde9926d13605ebad1adb8b0075.

Invoice PAID 800000/800000 VND; one additional payment of 500000 VND; ledger 3 rows; applications 2 rows totaling 800000 VND. Settlement COMPLETED; contract ENDED; Property release ACKNOWLEDGED; room AVAILABLE. Replay, incorrect amount and premature completion checks passed. One matching completion outbox event; live RabbitMQ delivery NOT RUN. Occupancy was seeded, not created by a new activation API call. Internal workload routes remained direct. Eureka disabled during QA16.

Evidence: QA16_GATEWAY_WRITE_2026-12-18.json

## 15. Eureka Discovery - 2026-12-18

QA17 PASS on the service checkpoints recorded in the QA17 JSON. The existing
Eureka registry (18761) reported exactly one UP loopback instance each for
Auth, Property, Rental, Billing, and Payment (5/5). The Discovery Gateway
(18090) passed all five routes (5/5) using the Finance `lb://` configuration.
Security passed 3/3: no token returned 401, an invalid token returned 401,
and an OWNER token on the internal route returned 403. Listener PIDs matched
before and after the checks, including the static Gateway and QA MySQL.

The original QA17 runner's Payment request used the completed QA16 synthetic
fixture. Direct Payment (18089), static Gateway (18080), and Discovery Gateway
(18090) all returned HTTP 404 with Payment code `HOLD_NOT_FOUND` for
`GET /api/deposit-receipts?holdId=…`. The corresponding Property
deposit-eligibility request returned 404. Read-only queries on QA MySQL 34780
found one matching Payment receipt and zero matching Property Room Hold rows.
Payment's by-hold API checks Property eligibility before reading the receipt.

The read-only continuation in `tools/Resume-FinanceQA17.ps1` uses the OWNER
receipt history contract. For the known receipt, each path returns the same
JSON array with zero entries, matching the audit table. Each path returns
`404 RECEIPT_NOT_FOUND` for a control UUID. The runner also verifies the
receipt ID, hold, room, property, customer, amount, status, and eligibility
via the existing direct Payment workload API. The runner retains these
assertions without changing production code or seeding a Room Hold.

Evidence: `QA17_EUREKA_DISCOVERY_2026-12-18.json`. A matching local copy is
at `D:\RentalFinanceQA\qa17-eureka-20261218-052541\discovery-summary.json`.
Dynamic Gateway Write, RabbitMQ Notification E2E, Notification registration,
and final CI were not run in QA17.

## Final CI and handoff to Quân

Remote refs verified on 2026-12-18. `origin/dev` is
`5398bf719caaf62bfaf62e775b5d67b97280267c`, Property lifecycle integration is
`2de6baa571502149dcb430fd2e0b71e4d6771033`, Rental Finance MVP is
`b97645211b22290c5e0b757dbde84a40ff85bc0a`, and
`origin/fix/quoc/finance-completion` matches local backend HEAD
`aaafb3a434f0cdf387d78af3ba07b53f07101d65`. The latter contains Finance source
`133215e411f21fde9926d13605ebad1adb8b0075` followed by an evidence commit.

Read-only merge simulations used committed Finance HEAD and a temporary Git object directory.
The `dev`, `integration/thien/property-lifecycle-final`, and
`review/thien/final-backend-20261213`
(`88295c2a553611647cf8094e8c5e03d30a8db449`) comparisons produced no textual conflicts.
The Rental MVP comparison has one content conflict in
`rental-service/src/main/java/com/rental/rental/repository/ContractDepositRepository.java`.
The clean simulations do not establish that the combined application starts or that its contracts agree.

The pending QA14 Payment patch and its HTTP test match the files in the tested
Payment build source by SHA-256. The patch sets the internal chain's bearer
authentication entry point. Archived QA14 results show the original missing-bearer
test failed and all three patched HTTP assertions passed.

1. Once the integration target is agreed and changes are authorized, assemble a candidate and record its exact SHA and the Payment patch. Include the tested Rental checkpoint and resolve the repository conflict by reviewing both sides for preserved deposit balance, hold, and apply behavior.
2. Run all jobs from `.github/workflows/backend-ci.yml` for that same SHA. Require the Java 25 reactor, Property and Rental MySQL integration profiles, and Payment and Billing MySQL jobs to pass. Archive Surefire and Failsafe reports. CI should use its disposable database containers. Any further local validation must use QA MySQL 34780.
3. On candidate artifacts, validate Flyway bootstrap and upgrades and rerun Finance regression and live acceptance. Exercise the Frontend against the candidate Gateway and capture both SHAs. Run a fresh dynamic Gateway write E2E and separately verify RabbitMQ publish, consume, and notification persistence with replay checks. Record each result independently.

## Final Finance Integration Review - 2026-12-18

`git fetch --no-tags origin` completed. The five remote checkpoint SHAs
listed above still match. The Finance checkout remains on
`finance/final-dec13` at `aaafb3a434f0cdf387d78af3ba07b53f07101d65`.
Two detached worktrees under `D:\RentalFinanceQA` hold the review builds.

### Payment and QA artifacts

- Payment `verify` on Java 25 passed with the exact pending QA14 production
  file and regression test. Surefire reported **139/139** across 18 suites,
  including **3/3** QA14 HTTP assertions, with zero failures, errors or skips.
  The repackaged review JAR SHA-256 is
  `F7ABC6CF92F8F3D1482674D6E9AE7035235603C198901D30784D7B479ED87443`.
  The running QA Payment JAR was retained. Payment MySQL ITs were not part
  of this `verify` run.
- QA14–QA17 JSON parsed and reconciled with the recorded counts, checkpoints,
  QA15/16 audit rows, and Payment artifact and patch hashes. The two QA17
  evidence copies match. The PowerShell runner parsed successfully. It is a
  local continuation for the pinned QA16 fixture and Windows runtime.
- Review of the intended files found no embedded passwords, JWTs, key
  material, workload secrets, DPAPI payloads or personal identifiers.
  The runner references the local DPAPI path and prompts for the OWNER
  password with a masked Windows field. The archived evidence contains
  synthetic audit totals, checkpoint hashes and assertion results.

### Rental integration experiment

Git reports four merge bases for Finance and Rental MVP. All four resolve
`ContractDepositRepository.java` to blob
`ce62371684a4a30dd72e99dc1ea200cf92c9254b`, with the receipt-exists check
and the applied-amount sum. Finance adds a receipt lookup that distinguishes
same-contract replay from a receipt already applied to a different contract.
Rental adds the ordered deposit query used by balance and hold services,
and the transactional balance-version increment used by its reservation
deposit application.

The detached experiment started from simulated tree
`9c04828585870818c84179e621107d9a21ddb015`, with Finance HEAD and Rental
MVP `b97645211b22290c5e0b757dbde84a40ff85bc0a` as inputs. It retains all
repository methods and increments `balance_version` after a new Finance
receipt or top-up is saved in the same transaction. Replay returns before
the write and leaves the version unchanged. Unit assertions cover writes,
replay, and rejection. This resolution stays in the detached worktree
`final-finance-review-rental` for Sáng's review.

Rental `verify` passed **337/337** across 37 suites, with zero failures,
errors or skips. The repackaged Rental review JAR SHA-256 is
`4C12499726EC7E72B8CEA8E9A4C89711AE1F8561C4A88C20EC56303EDA5C2FFE`.
Gateway `verify` on the same integration tree passed **27/27**, with zero
failures, errors or skips. Its repackaged JAR SHA-256 is
`8C421251C62877B07B9FC7C94A7DF18E7FEFA53642A341061CBFF11AEE641D73`.
The QA14 overlay was then copied into that tree. All 84 Payment source and
test files match the Payment regression worktree byte-for-byte.
The MySQL profile was not run. Its tests expect a `rental_test` schema and
default to port 3306. The QA account did not have a visible `rental_test`
schema on 34780. A dedicated QA schema and explicit JDBC override or the
disposable CI service are needed to validate the native upsert and
transactional behavior with real MySQL.

### Dynamic write readiness and ownership

Read-only preflight passed on the existing mixed-checkpoint QA runtime.
The Discovery Gateway was healthy, with all five expected Eureka registrations
and load-balanced routes to Billing, Payment, Rental and Property. The database
identified itself as isolated MySQL 34780. Pending activations and actionable
releases both numbered zero. The QA16 scenario depends on a fresh synthetic
settlement for the initial state and replay assertions, and its runner is
bound to static port 18080 and prior evidence paths. For dynamic write
acceptance, use a dedicated continuation pinned to 18090 and a new evidence
directory, then run on the agreed candidate artifacts. Dynamic Gateway Write
remains **NOT RUN**. This review created no financial fixture.

- Sáng reviews the Rental resolution, including balance-version behavior
  when applying a new Finance receipt or top-up, replay, and the MySQL
  migration and concurrency checks.
- Thiện confirms the Property target and validates occupancy/release identity
  and the acknowledgment after the candidate's dynamic write. Notification
  persistence and replay require a separate live RabbitMQ run.
- Quân selects the integration target, reviews Gateway routes and workload
  policies, and runs the five jobs defined in Backend CI on one candidate SHA.
  The Payment MySQL job explicitly selects `DepositReceiptMySqlIT` and
  `ContractDepositTopupMySqlIT`. Final CI and RabbitMQ Notification E2E
  remain **NOT RUN**.

### Proposed commits

1. `fix(payment): return 401 for unauthenticated settlement workloads`
   includes `SettlementWorkloadSecurityConfig.java` and
   `SettlementWorkloadHttpSecurityTest.java`.
2. `docs(qa): record Finance QA14–QA17 and integration review` includes
   this report and the four JSON evidence files under `docs/qa`.
3. `test(qa): add read-only Eureka discovery continuation` includes
   `tools/Resume-FinanceQA17.ps1`.

The experimental Rental resolution is a separate change for the agreed
integration target. No commits, merges, or pushes were performed.
