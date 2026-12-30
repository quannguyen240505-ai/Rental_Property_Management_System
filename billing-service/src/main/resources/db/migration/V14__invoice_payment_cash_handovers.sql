CREATE TABLE invoice_payment_cash_handovers (
    id CHAR(36) PRIMARY KEY,
    collection_id CHAR(36) NOT NULL,
    invoice_id CHAR(36) NOT NULL,
    property_id CHAR(36) NOT NULL,
    staff_user_id CHAR(36) NOT NULL,
    amount BIGINT NOT NULL CHECK (amount > 0),
    collection_reference VARCHAR(100) NOT NULL,
    handover_reference VARCHAR(100) NOT NULL,
    request_idempotency_key CHAR(36) NOT NULL,
    handed_over_at DATETIME(6) NOT NULL DEFAULT (UTC_TIMESTAMP(6)),
    status ENUM('PENDING_OWNER_CONFIRMATION', 'CONFIRMED') NOT NULL DEFAULT 'PENDING_OWNER_CONFIRMATION',
    confirmed_by CHAR(36),
    confirmed_at DATETIME(6),
    confirmation_idempotency_key CHAR(36),
    CONSTRAINT uk_cash_handover_collection UNIQUE (collection_id),
    CONSTRAINT uk_cash_handover_request_key UNIQUE (request_idempotency_key),
    CONSTRAINT uk_cash_handover_confirmation_key UNIQUE (confirmation_idempotency_key),
    CONSTRAINT fk_cash_handover_collection FOREIGN KEY (collection_id)
        REFERENCES invoice_payment_collections(id),
    CONSTRAINT fk_cash_handover_invoice FOREIGN KEY (invoice_id)
        REFERENCES invoices(id),
    CONSTRAINT chk_cash_handover_confirmation CHECK (
        (status = 'PENDING_OWNER_CONFIRMATION' AND confirmed_by IS NULL AND confirmed_at IS NULL
            AND confirmation_idempotency_key IS NULL)
        OR (status = 'CONFIRMED' AND confirmed_by IS NOT NULL AND confirmed_at IS NOT NULL
            AND confirmation_idempotency_key IS NOT NULL)
    ),
    INDEX ix_cash_handover_staff_time (staff_user_id, handed_over_at, id),
    INDEX ix_cash_handover_property_status (property_id, status, handed_over_at, id)
) ENGINE=InnoDB;
