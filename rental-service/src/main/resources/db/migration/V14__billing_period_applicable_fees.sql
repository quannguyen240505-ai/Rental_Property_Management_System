ALTER TABLE billing_period_snapshots
    ADD COLUMN applicable_fees JSON NULL,
    ADD COLUMN applicable_fees_status VARCHAR(16)
        NOT NULL DEFAULT 'UNSPECIFIED',
    ADD COLUMN applicable_fees_version BIGINT
        NOT NULL DEFAULT 0,
    ADD COLUMN applicable_fees_fingerprint CHAR(64) NULL,
    ADD CONSTRAINT chk_period_applicable_fees
        CHECK (
            (
                applicable_fees_status = 'UNSPECIFIED'
                AND applicable_fees IS NULL
                AND applicable_fees_version = 0
                AND applicable_fees_fingerprint IS NULL
            )
            OR
            (
                applicable_fees_status = 'CONFIRMED'
                AND applicable_fees IS NOT NULL
                AND JSON_TYPE(applicable_fees) = 'ARRAY'
                AND applicable_fees_version >= 1
                AND applicable_fees_fingerprint IS NOT NULL
            )
        );
