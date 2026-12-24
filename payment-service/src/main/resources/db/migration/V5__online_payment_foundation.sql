ALTER TABLE payment_transactions
    DROP INDEX uk_payment_transaction_idempotency,
    DROP INDEX uk_payment_transaction_provider,
    ADD COLUMN checkout_url VARCHAR(2048) NULL,
    ADD COLUMN verified_at DATETIME(6) NULL,
    ADD COLUMN billing_applied_at DATETIME(6) NULL,
    ADD COLUMN foundation_managed BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN active_invoice_id CHAR(36)
        GENERATED ALWAYS AS (
            CASE WHEN foundation_managed AND billing_applied_at IS NULL
                AND status IN ('PENDING', 'TIMEOUT', 'SUCCESS') THEN invoice_id END
        ) STORED,
    ADD CONSTRAINT uk_payment_tenant_idempotency UNIQUE (tenant_user_id, idempotency_key),
    ADD CONSTRAINT uk_payment_provider_reference UNIQUE (provider_name, provider_transaction_id),
    ADD CONSTRAINT uk_payment_active_invoice UNIQUE (active_invoice_id);
