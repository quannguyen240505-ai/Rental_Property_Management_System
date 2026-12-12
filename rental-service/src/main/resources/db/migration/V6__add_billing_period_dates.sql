
ALTER TABLE billing_period_snapshots
    ADD COLUMN period_start DATE NULL,
    ADD COLUMN period_end_exclusive DATE NULL;

ALTER TABLE billing_period_snapshots
    ADD CONSTRAINT chk_billing_period_dates
        CHECK (
            period_start IS NULL
                OR (
                period_end_exclusive IS NOT NULL
                    AND period_end_exclusive > period_start
                )
            );
