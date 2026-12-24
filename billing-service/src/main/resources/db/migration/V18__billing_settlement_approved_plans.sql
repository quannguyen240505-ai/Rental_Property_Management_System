-- An approved plan is not a financial operation. No invoice balance changes in this migration.
CREATE TABLE billing_settlement_approved_plans (
    settlement_id CHAR(36) PRIMARY KEY,
    final_invoice_id CHAR(36) NOT NULL,
    approved_draft_version BIGINT NOT NULL,
    plan_fingerprint CHAR(64) NOT NULL,
    plan_body JSON NOT NULL,
    approved_by CHAR(36) NOT NULL,
    approved_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_approved_settlement FOREIGN KEY (settlement_id) REFERENCES billing_settlements(id),
    CONSTRAINT fk_approved_final_invoice FOREIGN KEY (final_invoice_id) REFERENCES invoices(id)
);