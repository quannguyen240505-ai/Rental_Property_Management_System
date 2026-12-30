CREATE TABLE invoice_payment_collections (
    id CHAR(36) PRIMARY KEY,
    invoice_id CHAR(36) NOT NULL,
    property_id CHAR(36) NOT NULL,
    staff_user_id CHAR(36) NOT NULL,
    amount BIGINT NOT NULL CHECK (amount > 0),
    payment_method ENUM('CASH', 'BANK_TRANSFER') NOT NULL,
    -- Receipt evidence can contain an unknown, wrong-invoice or already-used approval ID.
    requested_approval_id CHAR(36),
    payment_reference VARCHAR(100) NOT NULL,
    idempotency_key CHAR(36) NOT NULL,
    recorded_at DATETIME(6) NOT NULL DEFAULT (UTC_TIMESTAMP(6)),
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING_OWNER_VERIFICATION',
    discrepancy_code VARCHAR(64),
    CONSTRAINT uk_invoice_collection_request UNIQUE (idempotency_key),
    CONSTRAINT fk_invoice_collection_invoice FOREIGN KEY (invoice_id) REFERENCES invoices(id),
    INDEX ix_invoice_collection_reference (invoice_id, payment_reference),
    INDEX ix_invoice_collection_queue (property_id, status, recorded_at, id)
) ENGINE=InnoDB;
