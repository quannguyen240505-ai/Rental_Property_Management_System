-- Immutable obligation identity; only a trusted Billing plan may initialize it.
CREATE TABLE settlement_payment_plans (
    settlement_id CHAR(36) PRIMARY KEY,
    checkout_id CHAR(36) NOT NULL UNIQUE,
    contract_id CHAR(36) NOT NULL,
    refund_due BIGINT NOT NULL,
    additional_due BIGINT NOT NULL,
    cancellation_fence_id CHAR(36) NULL UNIQUE,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
        ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT chk_settlement_payment_due CHECK (
        refund_due >= 0 AND additional_due >= 0 AND (refund_due = 0 OR additional_due = 0))
);

CREATE TABLE settlement_payment_evidence (
    id CHAR(36) PRIMARY KEY,
    settlement_id CHAR(36) NOT NULL,
    operation_id CHAR(36) NOT NULL UNIQUE,
    obligation VARCHAR(16) NOT NULL,
    amount BIGINT NOT NULL,
    method VARCHAR(16) NOT NULL,
    evidence_reference VARCHAR(255) NOT NULL UNIQUE,
    actual_at DATETIME(6) NOT NULL,
    confirmed_by CHAR(36) NOT NULL,
    confirmed_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_settlement_payment_plan FOREIGN KEY (settlement_id)
        REFERENCES settlement_payment_plans(settlement_id) ON DELETE RESTRICT,
    CONSTRAINT uk_settlement_payment_obligation UNIQUE (settlement_id, obligation),
    CONSTRAINT chk_settlement_payment_evidence CHECK (
        amount > 0 AND obligation IN ('REFUND','ADDITIONAL')
        AND method IN ('CASH','BANK_TRANSFER'))
);