-- Settlement applications share the invoice ledger, with an explicit source.
ALTER TABLE payment_applications
    DROP CHECK chk_payment_partial_approval_source,
    MODIFY source_type ENUM('PAYMENT_SERVICE','MANUAL','SETTLEMENT_DEPOSIT','SETTLEMENT_ADDITIONAL') NOT NULL,
    ADD CONSTRAINT chk_payment_partial_approval_source CHECK (partial_approval_id IS NULL OR source_type = 'MANUAL');
CREATE TABLE billing_settlement_contract_locks (contract_id CHAR(36) PRIMARY KEY);
CREATE TABLE billing_settlement_ledger (
    settlement_id CHAR(36) PRIMARY KEY,
    apply_operation_id CHAR(36) NOT NULL UNIQUE,
    apply_expected_version BIGINT NOT NULL,
    apply_ack_id CHAR(36) NULL UNIQUE,
    debt_offset_amount BIGINT NOT NULL,
    deduction_offset_amount BIGINT NOT NULL,
    additional_applied BOOLEAN NOT NULL DEFAULT FALSE,
    additional_evidence_id VARCHAR(255) NULL UNIQUE,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_settlement_ledger_settlement FOREIGN KEY (settlement_id) REFERENCES billing_settlements(id),
    CONSTRAINT chk_settlement_ledger_amounts CHECK (apply_expected_version>=0 AND debt_offset_amount>=0 AND deduction_offset_amount>=0)
);
CREATE TABLE billing_settlement_ledger_entries (
    id CHAR(36) PRIMARY KEY,
    settlement_id CHAR(36) NOT NULL,
    kind VARCHAR(24) NOT NULL,
    invoice_id CHAR(36) NULL,
    application_id CHAR(36) NULL UNIQUE,
    amount BIGINT NOT NULL,
    CONSTRAINT fk_settlement_entry_ledger FOREIGN KEY(settlement_id) REFERENCES billing_settlement_ledger(settlement_id),
    CONSTRAINT fk_settlement_entry_invoice FOREIGN KEY(invoice_id) REFERENCES invoices(id),
    CONSTRAINT fk_settlement_entry_application FOREIGN KEY(application_id) REFERENCES payment_applications(id),
    CONSTRAINT chk_settlement_entry CHECK(amount>0 AND kind IN ('DEBT_OFFSET','DEDUCTION_OFFSET','ADDITIONAL_DEBT','ADDITIONAL_DEDUCTION') AND
        ((kind IN ('DEBT_OFFSET','ADDITIONAL_DEBT') AND invoice_id IS NOT NULL AND application_id IS NOT NULL) OR
         (kind IN ('DEDUCTION_OFFSET','ADDITIONAL_DEDUCTION') AND invoice_id IS NULL AND application_id IS NULL)))
);