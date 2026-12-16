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
