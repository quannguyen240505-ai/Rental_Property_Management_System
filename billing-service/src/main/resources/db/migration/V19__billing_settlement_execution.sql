-- Persist immutable hold intent before the first remote call.
-- No balance is reduced by this migration or by recording a hold ACK.
CREATE TABLE billing_settlement_execution (
    settlement_id CHAR(36) PRIMARY KEY,
    stage VARCHAR(24) NOT NULL,
    hold_operation_id CHAR(36) NOT NULL UNIQUE,
    hold_expected_version BIGINT NOT NULL,
    hold_amount BIGINT NOT NULL,
    hold_ack_id CHAR(36) NULL UNIQUE,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_settlement_execution FOREIGN KEY (settlement_id) REFERENCES billing_settlements(id),
    CONSTRAINT chk_settlement_execution_hold CHECK (
        hold_expected_version >= 0 AND hold_amount >= 0 AND (
            (stage = 'HOLD_PENDING' AND hold_amount > 0 AND hold_ack_id IS NULL) OR
            (stage = 'HELD' AND hold_amount > 0 AND hold_ack_id IS NOT NULL) OR
            (stage = 'NO_DEPOSIT' AND hold_amount = 0 AND hold_ack_id IS NULL)
        )
    )
);