CREATE TABLE invoice_payment_reservations (
    id CHAR(36) PRIMARY KEY,
    invoice_id CHAR(36) NOT NULL,
    payment_transaction_id CHAR(36) NOT NULL,
    tenant_user_id CHAR(36) NOT NULL,
    requested_amount BIGINT NOT NULL CHECK (requested_amount > 0),
    currency CHAR(3) NOT NULL CHECK (currency = 'VND'),
    status ENUM('RESERVED', 'CHECKOUT_STARTED', 'RELEASED', 'REJECTED') NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    resolved_at DATETIME(6) NULL,
    resolution_reason VARCHAR(80) NULL,
    resolution_evidence_reference VARCHAR(120) NULL,
    active_invoice_id CHAR(36) GENERATED ALWAYS AS (
        CASE WHEN status IN ('RESERVED', 'CHECKOUT_STARTED') THEN invoice_id END
    ) STORED,
    CONSTRAINT fk_reservation_invoice FOREIGN KEY (invoice_id) REFERENCES invoices(id),
    CONSTRAINT uk_reservation_transaction UNIQUE (payment_transaction_id),
    CONSTRAINT uk_active_invoice_reservation UNIQUE (active_invoice_id),
    CONSTRAINT chk_reservation_resolution CHECK (
        (status IN ('RESERVED', 'CHECKOUT_STARTED') AND resolved_at IS NULL AND resolution_reason IS NULL)
        OR (status IN ('RELEASED', 'REJECTED') AND resolved_at IS NOT NULL AND resolution_reason IS NOT NULL)
    )
);

CREATE TABLE manual_payment_reconciliation (
    idempotency_key CHAR(36) PRIMARY KEY,
    invoice_id CHAR(36) NOT NULL,
    reported_by CHAR(36) NOT NULL,
    amount BIGINT NOT NULL CHECK (amount > 0),
    payment_method ENUM('CASH', 'BANK_TRANSFER') NOT NULL,
    payment_reference VARCHAR(100) NOT NULL,
    reservation_id CHAR(36) NULL,
    reason VARCHAR(80) NOT NULL,
    status ENUM('OPEN') NOT NULL DEFAULT 'OPEN',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_manual_reconciliation_reference UNIQUE (invoice_id, payment_reference),
    CONSTRAINT fk_manual_reconciliation_invoice FOREIGN KEY (invoice_id) REFERENCES invoices(id),
    CONSTRAINT fk_manual_reconciliation_reservation FOREIGN KEY (reservation_id) REFERENCES invoice_payment_reservations(id)
);
