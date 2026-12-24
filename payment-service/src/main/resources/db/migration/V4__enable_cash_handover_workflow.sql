-- Collection role cannot be inferred safely for historical receipts.
ALTER TABLE deposit_receipts ADD COLUMN collected_as VARCHAR(8) NULL;
CREATE INDEX idx_receipt_customer_created ON deposit_receipts(customer_id, created_at);

-- OWNER identity is recorded when the cash is actually received.
ALTER TABLE cash_handovers MODIFY COLUMN owner_id CHAR(36) NULL;
