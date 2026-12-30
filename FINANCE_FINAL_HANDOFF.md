# Finance final handoff

## Scope and service boundaries

- Payment handles the immutable hold receipt and OWNER verification, plus separate contract deposit top-ups with retry keys. Rental applies verified receipts and owns contract activation.
- Billing owns meter readings, evidence images, invoice drafts and issuance, recording confirmed cash or bank transfers, read-only payment history and debt summaries. Manual payments update the ledger and invoice together. Online provider integration is outside this delivery.
- OWNER operates the finance screens. TENANT sees their own published invoices, payment history and debt. Staff permissions remain those of the implemented endpoints. Auth requires contract integration for default CUSTOMER-to-TENANT conversion. QA exercised its existing manual OWNER confirmation setting separately.

## API and configuration

- Deposit collections and top-ups use `/api/deposit-receipts` and `/api/payments/contracts/{id}/deposit-topups`. Apply a verified receipt with `/api/contracts/{id}/deposits` or `/deposits/topups`, then activate with Rental's contract API.
- `POST /api/meter-readings` accepts JSON or multipart (`reading` JSON and `image`). Billing checks room and property through Property using the caller's bearer. Managed evidence is read via `GET /api/meter-readings/evidence/{uuid}`.
- `/api/invoices` provides create, lookup and issue. `POST /api/invoices/{id}/manual-payments` records a confirmed receipt. The keyed GET reconciles a retry. `GET /api/invoices/{id}/payment-history` returns authorized read-only entries without retry keys. Use `/api/invoices/me`, `/api/debts` and `/api/debts/me` for account views.
- Build BE with Java 25 and Maven. Build FE with Node and `npm ci`, then `npm run test` and `npm run build`. Supply distinct service JDBC URLs and service credentials through deployment configuration. Enable Eureka for Gateway discovery, or disable it when exercising direct ports. Configure `AUTH_INTERNAL_SERVICE_KEY` consistently across Auth callers, the Auth introspection/base URLs, `PROPERTY_BASE_URL`, `PROPERTY_SERVICE_URL`, `RENTAL_SERVICE_URL` and `PAYMENT_SERVICE_URL` as applicable. The FE direct proxy is `proxy.payment-local.json`. Its Billing target expects port 8087 while Billing's default is 8084. Gateway mode uses the default FE proxy.

## MySQL and evidence

- Payment V3 adds separate top-up records, locks and audit rows. Billing V3 adds the nullable manual payment method and uniqueness by invoice, source and reference. Check historical non-null duplicate references before applying Billing V3. Resolve duplicates through an approved reconciliation plan. Flyway validation remains enabled. Billing schema changes in SOA-06 through SOA-08A are additive at the API layer and require no new migration.
- Set `BILLING_EVIDENCE_DIRECTORY` to a private persistent volume shared by Billing replicas. Restrict filesystem write access to the service identity. Align gateway and proxy request-size limits with `BILLING_EVIDENCE_MAX_SIZE` and `BILLING_EVIDENCE_MAX_REQUEST_SIZE`. Defaults are 5 MiB per file and 6 MiB per request. Only decoded JPEG/PNG are served. File and decoded image limits apply, including 6000 pixels per side, 12 million pixels and an estimated 48 MiB raster. Billing runs one image processing operation at a time per instance; the busy response is 503 and can be retried.
- Back up and restore the database and image volume at a coordinated recovery point. Compare managed references with UUID-named files after restore. Confirm transaction outcome and quarantine unlinked files before an approved purge. Keep existing files and legacy URLs intact.

## Release limitations

- DEP-15 remains open. Rental can activate a deposit-complete contract while Property keeps the room RESERVED. Coordinate idempotent occupancy synchronization and reconciliation with those teams.
- HARD-02 and HARD-03 await agreement on prorating, adjustments and allocation of utility charges. The current server verifies invoice context and integer arithmetic. It still accepts caller-supplied rent and utility quantities. See [the policy proposal](docs/api-contract/FINANCIAL_INTEGRITY.md).
- The deployed model has a single global OWNER role. Cross-owner isolation was outside live acceptance. Gateway multipart handling requires a deployed Gateway/Eureka test before release.

## Deployment checklist

1. Verify target schema identities, credentials and service URLs.
2. Back up databases and the evidence volume; check historical payment reference duplicates.
3. Apply and validate Flyway, then check Auth introspection and health.
4. Validate storage permissions and shared-volume access; exercise upload and authenticated download through Gateway.
5. Run an isolated OWNER/TENANT finance smoke and check ledger and file reconciliation.
6. Review Git file lists. Keep QA databases, evidence, credentials, logs, JARs, bundles, node_modules, Chrome profiles and temporary patches outside the PR.

## Proposed commits and PR text

- **BE** `feat(billing): validate meter context and add private evidence and payment history`
  Add Property-backed meter validation, transactional private evidence and invoice payment history. Include API details, security limits and integration coverage. Review the existing Payment/Rental top-up and Billing V3 commits together.
- **FE** `feat(billing): show payment history and upload meter evidence`
  Show role-scoped payment history, add optional image upload with preview and progress, and preserve legacy link display and existing invoice workflows.

The PR testing section should cite the final regression and direct QA smoke below. Keep DEP-15, HARD-02, HARD-03 and Gateway validation explicit in the release checklist.

## SOA-08A verification

- Billing, Payment, Rental, Property and Auth passed 76, 89, 127, 108 and 23 non-MySQL tests. Isolated MySQL suites passed 21, 9, 1, 14 and 8 tests. The final counts are 423 non-MySQL and 53 MySQL tests, with zero failures or skips. Exact test schema guards were adapted only in isolated QA copies where required, including the two Auth context checks.
- Angular passed 287/287 tests and production build. npm registry advisory lookup was unavailable.
- Fresh Payment and Billing V1-to-V3 migrations and V2-to-V3 upgrades with legacy fixtures passed on a separate QA instance. Billing preserved the prior amount and reference with a null method; Payment preserved the legacy receipt amount, status and method.
- Fresh direct-port smoke used the final JARs and Angular bundle. The VND 600,000 deposit plus VND 400,000 top-up activated the contract. The room remained RESERVED (DEP-15). Two meter readings with evidence fed the VND 2,680,000 invoice. Manual cash and bank transfer reconciled to two ledger entries and zero debt. An identical cash retry created no extra entry. Both evidence hashes matched their managed files.
- Chrome Headless verified OWNER evidence and payment history and TENANT access to their own paid invoice, two history entries and zero debt after reload. Auth returned HTTP 409 for default CUSTOMER-to-TENANT conversion. The separate manual QA setting allowed the TENANT check. The notifications endpoint returned 404 in the finance-only proxy. Finance requests had no unexpected failures.
- Gateway and Eureka had no local listener. Gateway multipart forwarding remains blocked.
