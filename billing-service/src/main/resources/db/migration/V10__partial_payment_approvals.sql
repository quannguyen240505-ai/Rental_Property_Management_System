CREATE TABLE partial_payment_approvals (
    id CHAR(36) PRIMARY KEY,
    invoice_id CHAR(36) NOT NULL,
    property_id CHAR(36) NOT NULL,
    approved_by CHAR(36) NOT NULL,
    amount BIGINT NOT NULL CHECK (amount > 0),
    reason VARCHAR(500) NOT NULL,
    approved_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_partial_approval_invoice UNIQUE (id, invoice_id),
    CONSTRAINT fk_partial_approval_invoice FOREIGN KEY (invoice_id) REFERENCES invoices(id)
);

ALTER TABLE payment_applications
    ADD COLUMN partial_approval_id CHAR(36) NULL,
    ADD CONSTRAINT uk_payment_partial_approval UNIQUE (partial_approval_id),
    ADD CONSTRAINT fk_payment_partial_approval FOREIGN KEY (partial_approval_id, invoice_id)
        REFERENCES partial_payment_approvals(id, invoice_id),
    ADD CONSTRAINT chk_payment_partial_approval_source
        CHECK (partial_approval_id IS NULL OR source_type = 'MANUAL');

ALTER TABLE manual_payment_reconciliation
    ADD COLUMN requested_approval_id CHAR(36) NULL;
