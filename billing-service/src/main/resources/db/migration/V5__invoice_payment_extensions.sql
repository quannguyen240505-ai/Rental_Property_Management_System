ALTER TABLE invoices ADD COLUMN original_due_date DATE;

UPDATE invoices
SET original_due_date = due_date, updated_at = updated_at
WHERE status IN ('ISSUED', 'PARTIALLY_PAID', 'PAID', 'OVERDUE') OR issue_date IS NOT NULL;

UPDATE invoices
SET due_date = NULL, updated_at = updated_at
WHERE status = 'DRAFT' AND issue_date IS NULL AND due_date IS NOT NULL;

CREATE TABLE invoice_payment_extensions (
    id CHAR(36) PRIMARY KEY,
    invoice_id CHAR(36) NOT NULL,
    tenant_user_id CHAR(36) NOT NULL,
    reason VARCHAR(500) NOT NULL,
    requested_due_date DATE NOT NULL,
    due_date_before_request DATE NOT NULL,
    status ENUM('PENDING', 'APPROVED', 'REJECTED', 'CLOSED_PAID') NOT NULL,
    created_at DATETIME(6) NOT NULL,
    reviewed_at DATETIME(6),
    reviewed_by CHAR(36),
    review_reason VARCHAR(500),
    pending_invoice_id CHAR(36) GENERATED ALWAYS AS
        (CASE WHEN status = 'PENDING' THEN invoice_id END) STORED,
    CONSTRAINT uq_invoice_pending_extension UNIQUE (pending_invoice_id),
    CONSTRAINT fk_invoice_payment_extension FOREIGN KEY (invoice_id) REFERENCES invoices(id),
    INDEX idx_invoice_extension_history (invoice_id, created_at, id)
);
