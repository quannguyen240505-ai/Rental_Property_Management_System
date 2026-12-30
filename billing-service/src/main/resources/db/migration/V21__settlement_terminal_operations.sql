-- Commands are committed before HTTP; ACK and notification are committed together.
CREATE TABLE billing_settlement_terminal_operations (
    settlement_id CHAR(36) PRIMARY KEY,
    operation_id CHAR(36) NOT NULL UNIQUE,
    kind VARCHAR(16) NOT NULL,
    cancellation_fence_id CHAR(36) NULL UNIQUE,
    payment_fenced BOOLEAN NOT NULL DEFAULT FALSE,
    expected_balance_version BIGINT NULL,
    rental_ack_id CHAR(36) NULL UNIQUE,
    finished_at DATETIME(6) NULL,
    CONSTRAINT fk_settlement_terminal FOREIGN KEY(settlement_id) REFERENCES billing_settlements(id),
    CONSTRAINT chk_settlement_terminal CHECK (
        (kind='COMPLETE' AND cancellation_fence_id IS NULL AND expected_balance_version IS NULL AND payment_fenced=FALSE)
        OR (kind='CANCEL' AND cancellation_fence_id IS NOT NULL)),
    CONSTRAINT chk_settlement_terminal_finish CHECK (rental_ack_id IS NULL OR finished_at IS NOT NULL)
);
CREATE TABLE billing_settlement_refund_notifications (
    settlement_id CHAR(36) PRIMARY KEY,
    evidence_reference VARCHAR(255) NOT NULL UNIQUE,
    CONSTRAINT fk_settlement_refund_notice FOREIGN KEY(settlement_id) REFERENCES billing_settlements(id)
);