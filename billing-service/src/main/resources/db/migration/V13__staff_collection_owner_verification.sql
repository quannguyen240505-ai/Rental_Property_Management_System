ALTER TABLE invoice_payment_collections
    ADD COLUMN verification_discrepancy_code VARCHAR(64) NULL,
    ADD COLUMN verification_idempotency_key CHAR(36) NULL,
    ADD COLUMN verified_by CHAR(36) NULL,
    ADD COLUMN verified_at DATETIME(6) NULL,
    ADD COLUMN payment_application_id CHAR(36) NULL,
    ADD CONSTRAINT uk_collection_verification_key UNIQUE (verification_idempotency_key),
    ADD CONSTRAINT uk_collection_payment_application UNIQUE (payment_application_id),
    ADD CONSTRAINT fk_collection_payment_application FOREIGN KEY (payment_application_id)
        REFERENCES payment_applications(id),
    ADD CONSTRAINT chk_collection_verification_state CHECK (
        (status = 'PENDING_OWNER_VERIFICATION' AND verification_idempotency_key IS NULL
            AND verified_by IS NULL AND verified_at IS NULL AND payment_application_id IS NULL
            AND verification_discrepancy_code IS NULL)
        OR (status = 'APPLIED' AND verification_idempotency_key IS NOT NULL
            AND verified_by IS NOT NULL AND verified_at IS NOT NULL AND payment_application_id IS NOT NULL
            AND verification_discrepancy_code IS NULL)
        OR (status = 'RECONCILIATION_REQUIRED' AND verification_idempotency_key IS NOT NULL
            AND verified_by IS NOT NULL AND verified_at IS NOT NULL AND payment_application_id IS NULL
            AND verification_discrepancy_code IS NOT NULL)
    );
