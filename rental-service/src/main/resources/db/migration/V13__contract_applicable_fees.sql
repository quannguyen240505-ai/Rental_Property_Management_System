ALTER TABLE rental_contracts
    ADD COLUMN applicable_fees JSON NULL,
    ADD COLUMN applicable_fees_status VARCHAR(16)
        NOT NULL DEFAULT 'UNSPECIFIED',
    ADD COLUMN applicable_fees_version BIGINT
        NOT NULL DEFAULT 0,
    ADD COLUMN applicable_fees_fingerprint CHAR(64) NULL,
    ADD COLUMN applicable_fees_confirmed_at DATETIME(6) NULL,
    ADD COLUMN applicable_fees_confirmed_by BINARY(16) NULL,
    ADD CONSTRAINT chk_contract_applicable_fees_state
        CHECK (
            (
                applicable_fees_status = 'UNSPECIFIED'
                AND applicable_fees IS NULL
                AND applicable_fees_version = 0
                AND applicable_fees_fingerprint IS NULL
                AND applicable_fees_confirmed_at IS NULL
                AND applicable_fees_confirmed_by IS NULL
            )
            OR
            (
                applicable_fees_status = 'CONFIRMED'
                AND applicable_fees IS NOT NULL
                AND JSON_TYPE(applicable_fees) = 'ARRAY'
                AND applicable_fees_version >= 1
                AND applicable_fees_fingerprint IS NOT NULL
                AND applicable_fees_confirmed_at IS NOT NULL
                AND applicable_fees_confirmed_by IS NOT NULL
            )
        );
