-- Do not silently reconcile pre-existing duplicate manual references.
ALTER TABLE payment_applications
    ADD COLUMN manual_method ENUM('CASH','BANK_TRANSFER') NULL,
    ADD CONSTRAINT uk_invoice_manual_reference UNIQUE (invoice_id, source_type, manual_reference);
