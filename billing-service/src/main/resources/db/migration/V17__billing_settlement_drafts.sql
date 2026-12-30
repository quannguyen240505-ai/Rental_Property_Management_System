-- Draft snapshots only. No ledger movement or approval is performed by this migration.
CREATE TABLE billing_settlements (
    id CHAR(36) PRIMARY KEY,
    contract_id CHAR(36) NOT NULL,
    checkout_id CHAR(36) NOT NULL UNIQUE,
    room_id CHAR(36) NOT NULL,
    property_id CHAR(36) NOT NULL,
    tenant_user_id CHAR(36) NOT NULL,
    checkout_date DATE NOT NULL,
    owner_user_id CHAR(36) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'DRAFT',
    draft_version BIGINT NOT NULL DEFAULT 0,
    deposit_balance_version BIGINT NOT NULL,
    recorded_outstanding_amount BIGINT NOT NULL,
    rental_available_amount BIGINT NOT NULL,
    pending_deduction_amount BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
        ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT chk_billing_settlement_status CHECK (status IN
        ('DRAFT', 'APPROVED', 'PROCESSING', 'READY_FOR_COMPLETION', 'COMPLETED', 'CANCELLED')),
    CONSTRAINT chk_billing_settlement_snapshot CHECK (
        draft_version >= 0 AND deposit_balance_version >= 0 AND recorded_outstanding_amount >= 0
        AND rental_available_amount >= 0 AND pending_deduction_amount >= 0)
);
CREATE INDEX idx_billing_settlement_contract ON billing_settlements(contract_id);

CREATE TABLE billing_settlement_deductions (
    settlement_id CHAR(36) NOT NULL,
    line_number INT NOT NULL,
    description VARCHAR(255) NOT NULL,
    evidence_reference VARCHAR(255) NOT NULL,
    amount BIGINT NOT NULL,
    PRIMARY KEY (settlement_id, line_number),
    CONSTRAINT fk_billing_settlement_deduction FOREIGN KEY (settlement_id)
        REFERENCES billing_settlements(id) ON DELETE RESTRICT,
    CONSTRAINT chk_billing_settlement_deduction CHECK (line_number > 0 AND amount > 0)
);
