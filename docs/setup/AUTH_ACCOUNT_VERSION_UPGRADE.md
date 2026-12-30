# Auth account optimistic locking — schema upgrade and QA

Auth uses Hibernate ddl-auto=update rather than Flyway. The new AppUser @Version maps to users.row_version (BIGINT NOT NULL DEFAULT 0), independent of token_version. Hibernate includes the row version in ORM update predicates; stale writes fail rather than overwrite a newer account. The existing role-change audit stays in the same transaction. HTTP account conflicts are reported as 409 ACCOUNT_CONCURRENT_UPDATE. Reload and reauthorize a new operation rather than automatically retrying a stale decision.

## Rollout gate

This PR does not execute SQL or deploy Auth. Before deploying to an existing database, use a backed-up, isolated MySQL 8 copy to verify schema upgrade and preservation of account identifiers, role, status, password hashes, token_version and audit records. Do not export password hashes or credentials in evidence. Confirm the actual schema name and inspect information_schema.columns for users.row_version. If the column does not exist, the intended additive DDL (run once by the authorized operator on the verified schema) is:

```sql
ALTER TABLE users ADD COLUMN row_version BIGINT NOT NULL DEFAULT 0;
```

If already present, validate type, nullability and existing values; do not drop/recreate it or reset versions. On a fresh schema Hibernate creates the column. Verify startup and the column on the upgraded copy rather than assuming automatic schema update succeeded. Coordinate a maintenance window: stop all old Auth writers before upgrading and start only version-aware writers afterward. Mixed-version writers or direct SQL updates bypass the guarantee. Do not reset token_version. Keep backup/restore and application rollback plans; no untested production migration.

## Tests

AccountConcurrencyIntegrationTest exercises overlapping independent transactions against the existing Auth test profile (GitHub CI MySQL 8), including lock vs stale role and audit rollback, role vs stale profile, and password rotation vs stale logout. AccountConflictHandlerTest checks the sanitized conflict contract. Run Auth regression and verify exact-head CI; separately exercise real HTTP conflict handling and populated-schema upgrade in isolated QA. The tests do not prove all cross-service race conditions or protect direct database writes.

## Non-goals

No CUSTOMER-to-TENANT verifier, no new scope, no manual confirmation enablement, no automatic retries or idempotency semantics. Remote Rental evidence freshness and cross-service lifecycle fencing remain separate integration requirements.
