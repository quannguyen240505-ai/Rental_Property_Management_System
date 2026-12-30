ALTER TABLE invoices
    ADD COLUMN cancelled_by VARCHAR(36) NULL,
    ADD COLUMN cancelled_at DATETIME(6) NULL,
    ADD COLUMN cancellation_reason VARCHAR(500) NULL;
