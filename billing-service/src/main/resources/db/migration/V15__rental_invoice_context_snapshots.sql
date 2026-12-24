ALTER TABLE invoices
    MODIFY billing_period CHAR(7) NULL,
    ADD COLUMN rental_period_number INT NULL,
    ADD COLUMN active_rental_period_number INT GENERATED ALWAYS AS
        (CASE WHEN status <> 'CANCELLED' THEN rental_period_number END) STORED,
    ADD CONSTRAINT chk_invoice_period_identity CHECK (
        (billing_period IS NOT NULL AND rental_period_number IS NULL) OR
        (billing_period IS NULL AND rental_period_number IS NOT NULL AND rental_period_number BETWEEN 1 AND 1200)
    ),
    ADD CONSTRAINT uk_invoice_active_rental_period UNIQUE (contract_id, active_rental_period_number),
    ADD INDEX idx_invoice_contract_rental_period (contract_id, rental_period_number);

CREATE TABLE billing_rental_context_snapshots (
    invoice_id CHAR(36) PRIMARY KEY,
    context_body JSON NOT NULL,
    CONSTRAINT fk_billing_rental_context_invoice FOREIGN KEY (invoice_id) REFERENCES invoices(id) ON DELETE CASCADE
);
