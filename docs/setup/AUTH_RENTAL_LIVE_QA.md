# Auth–Rental live QA harness (phase 1)

This is an opt-in acceptance probe, not a deployment script. It never launches services, provisions databases, changes configuration, seeds Rental rows or sends payments. It makes a real irreversible CUSTOMER-to-TENANT promotion via HTTP on one disposable test user. Do not run against an existing environment, production, or shared demo data. No automatic cleanup/demotion.

## Candidate and isolation

At authoring: BE dev 9256acb941a69c9e9535eaa135636522c012142d; Auth #54 merge 3e1b9b0f17791fd94606b64a958dfe56b7755313; Rental #44 148109adc621f63c0fde510d109df3f5d4ee4f61 is not integrated; FE #33 merge dc955dcd4c4037cedd1abf11bf75602c184902da. These are reference SHAs, not a joint tested build. Pin the final integrated Backend SHA containing this harness and the chosen FE SHA. Use clean checkouts; verify that the running JARs actually came from those checkouts (record JAR SHA256 and build commands separately). The probe checks Git HEAD and cleanliness, not process provenance.

Use a fresh disposable MySQL instance (e.g. 127.0.0.1:13307) with unique QA-only schemas and least-privilege schema accounts. Override Auth AUTH_DB_URL and Rental SPRING_DATASOURCE_URL explicitly; never inherit their default DB URL. Verify DB host/port/schema from startup evidence before starting services. Bind Auth at 127.0.0.1:18081 and Rental at 127.0.0.1:18083 using SERVER_ADDRESS and SERVER_PORT. Disable Eureka for this direct-service test. Do not start payment providers or schedulers; keep other workload clients and feature gates disabled. Run in an isolated VM/network if possible. Loopback and an acknowledgement are guardrails, not proof of database isolation: operator must verify this before running.

## QA-only configuration

Generate ephemeral RSA PKCS#8 private and X.509 public PEM files, random dedicated client secret and BCrypt cost 12 hash using the existing [workload testing guide](WORKLOAD_AUTHENTICATION_TESTING.md). Keep keys outside Git. Use test-only JWT_SECRET and AUTH_INTERNAL_SERVICE_KEY (at least 32 bytes each); do not reuse deployed secrets.

Auth:
- WORKLOAD_AUTH_ENABLED=true
- WORKLOAD_AUTH_ISSUER=http://127.0.0.1:18081
- WORKLOAD_AUTH_ACTIVE_KID=qa-tenant-role
- WORKLOAD_AUTH_PRIVATE_KEY_PATH / WORKLOAD_AUTH_PUBLIC_KEY_PATH point to ephemeral files
- WORKLOAD_AUTH_RENTAL_ROLE_VERIFIER_ENABLED=true
- WORKLOAD_AUTH_RENTAL_ROLE_VERIFIER_SECRET_HASH=matching BCrypt hash
- AUTH_RENTAL_ROLE_VERIFIER_ENABLED=true
- AUTH_RENTAL_ROLE_VERIFIER_BASE_URL=http://127.0.0.1:18083
- AUTH_RENTAL_ROLE_VERIFIER_CLIENT_SECRET=matching plaintext secret
- OWNER_BOOTSTRAP_USERNAME / PASSWORD / EMAIL: disposable owner

Rental (verify property binding against final candidate; #44 has conflicting YAML/config prefixes):
- RENTAL_TENANT_ROLE_VERIFIER_ENABLED=true
- pass explicit Spring command-line properties --rental.workload.internal-enabled=true --rental.workload.issuer=http://127.0.0.1:18081 --rental.workload.jwks-url=http://127.0.0.1:18081/oauth2/jwks until the provider config is reconciled.
- AUTH_INTROSPECT_URL=http://127.0.0.1:18081/internal/auth/introspect and matching QA AUTH_INTERNAL_SERVICE_KEY
- no automatic scheduler, no historical occupancy gate.

## Fixture prerequisite

Prepare one fresh ACTIVE CUSTOMER via actual Auth registration and a matching authoritative Rental tenant profile and ACTIVE contract with durable acknowledged OCCUPY, plus a second denied contract (e.g. DRAFT). Use the final provider team's supported QA flow and record Property ACK provenance. Do not manufacture an ACK or manually edit production rows. The probe cannot produce these fixtures until Property/Rental integration is available. Confirm the OWNER is authorized for the test property. Synchronize clocks.

## Execute

Python 3.11+ and Git; standard library only. In the shell populate QA_OWNER_USERNAME, QA_OWNER_PASSWORD, QA_CUSTOMER_USERNAME, QA_CUSTOMER_PASSWORD and QA_VERIFIER_CLIENT_SECRET from QA configuration without committing/logging them. Explicitly set QA_E2E_ACK=I_CONFIRM_DISPOSABLE_LOCAL_QA only after verifying isolation. Use a fresh evidence file outside both checkouts. Example command (replace placeholders):

    python scripts/qa/auth_rental_e2e.py --auth http://127.0.0.1:18081 --rental http://127.0.0.1:18083 --backend-checkout . --backend-sha <full-integrated-sha> --frontend-checkout <clean-fe-directory> --frontend-sha <full-fe-sha> --active-contract <uuid> --denied-contract <uuid> --denied-reason CONTRACT_NOT_ACTIVE --evidence <new-external-report.json>

The probe checks real OAuth-issued JWT acceptance by Rental, public RSA JWKS, missing/user token rejection, wrong audience/scope issuance rejection, positive and negative evidence, CUSTOMER forbidden, missing idempotency key, denied contract with no role/history change, actual promotion, same-key replay with one audit entry, changed-payload conflict, old user token rejected and fresh TENANT login. No bearer tokens, passwords, raw bodies or secrets are written to evidence. Exit 0 means these probe checks passed; exit 1 means incomplete/failed; never overwrite an evidence file. If failure occurs after PATCH, inspect actual state and audit before retrying; the fixture may already be promoted. Use a fresh fixture for another complete run.

## Offline harness check

    python -B -m unittest discover -s scripts/qa -p "test_*.py"

These are guard/unit tests only, not live E2E.

## Remaining acceptance (not automated by this probe)

- Wrong-client or wrong-audience signed JWT actually sent to Rental (current probe checks issuance denial only); invalid signature, expired token and unavailable JWKS.
- Real missing/mismatched OCCUPY evidence, checkout/release conflict, DB failure, provider unavailable and stale evidence; assert no Auth mutation.
- Concurrent lock/role change and lost response after commit; verify exact receipt, tokenVersion and one audit row using read-only QA DB evidence. No SQL mutation by harness.
- Gateway route/CORS and actual browser recovery with FE feature gate QA-only enabled. FE SHA pin is provenance only, not browser testing.
- Finance own historical receipts, actual Property lifecycle, full payment/checkout/notification E2E.
- Verify QA migration upgrade on disposable backed-up schema, exact artifact SHA, native exit codes and sanitized logs. Restore/dispose environment; do not turn on deployment flags.

A successful phase-1 probe is not full-system E2E, cannot prove distributed atomicity, and is not permission to enable production.
