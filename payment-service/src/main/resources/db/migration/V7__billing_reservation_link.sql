ALTER TABLE payment_transactions
    ADD COLUMN reservation_managed BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN billing_reservation_id CHAR(36) NULL,
    ADD COLUMN provider_create_claimed BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT uk_payment_billing_reservation UNIQUE (billing_reservation_id),
    ADD CONSTRAINT chk_payment_provider_claim CHECK (
        NOT provider_create_claimed OR (reservation_managed AND billing_reservation_id IS NOT NULL)
    );
