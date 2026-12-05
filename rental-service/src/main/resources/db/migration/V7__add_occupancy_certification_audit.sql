
-- Record the authenticated actor and timestamp
-- for each explicitly certified billing period.
-- Historical rows are not fabricated or backfilled.

ALTER TABLE billing_period_snapshots
    ADD COLUMN certified_by BINARY(16) NULL,
    ADD COLUMN certified_at DATETIME(6) NULL,
    ADD COLUMN certification_note VARCHAR(1000) NULL;

CREATE INDEX idx_billing_period_certified_by
    ON billing_period_snapshots (certified_by);
