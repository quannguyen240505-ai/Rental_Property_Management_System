-- Separate receipts preserve the one-receipt-per-Hold invariant and the original amount.
CREATE TABLE contract_deposit_topup_locks (
    contract_id CHAR(36) PRIMARY KEY
);

CREATE TABLE contract_deposit_topups (
    id CHAR(36) PRIMARY KEY,
    contract_id CHAR(36) NOT NULL,
    property_id CHAR(36) NOT NULL,
    room_id CHAR(36) NOT NULL,
    customer_id CHAR(36) NOT NULL,
    hold_id CHAR(36),
    collected_by CHAR(36) NOT NULL,
    amount BIGINT NOT NULL,
    payment_method ENUM('CASH', 'BANK_TRANSFER') NOT NULL,
    evidence_url VARCHAR(500),
    idempotency_key CHAR(36) NOT NULL,
    status ENUM('REPORTED', 'OWNER_VERIFIED') NOT NULL DEFAULT 'REPORTED',
    verified_by CHAR(36),
    verified_at DATETIME,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_contract_topup_amount CHECK (amount > 0),
    CONSTRAINT uk_contract_topup_retry UNIQUE (contract_id, idempotency_key)
);

CREATE TABLE contract_deposit_topup_audit (
    id CHAR(36) PRIMARY KEY,
    receipt_id CHAR(36) NOT NULL,
    changed_by CHAR(36) NOT NULL,
    event_type ENUM('COLLECTED', 'OWNER_VERIFIED') NOT NULL,
    changed_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_contract_topup_audit_receipt FOREIGN KEY (receipt_id)
        REFERENCES contract_deposit_topups(id) ON DELETE RESTRICT,
    CONSTRAINT uk_contract_topup_audit_event UNIQUE (receipt_id, event_type)
);
