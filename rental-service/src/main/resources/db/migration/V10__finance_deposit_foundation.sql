-- Rental Finance Deposit Foundation
-- Rental owns deposit allocations and durable operation acknowledgements.
-- Billing owns debt and settlement calculations.
-- Payment owns actual collection and refund evidence.
CREATE TABLE rental_deposit_balances (
    contract_id BINARY(16) NOT NULL,
    balance_version BIGINT NOT NULL DEFAULT 0,
    consumed_amount BIGINT NOT NULL DEFAULT 0,
    refunded_amount BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT pk_rental_deposit_balances
        PRIMARY KEY (contract_id),
    CONSTRAINT fk_deposit_balance_contract
        FOREIGN KEY (contract_id)
        REFERENCES rental_contracts(id),
    CONSTRAINT chk_balance_version
        CHECK (balance_version >= 0),
    CONSTRAINT chk_deposit_consumed
        CHECK (consumed_amount >= 0),
    CONSTRAINT chk_deposit_refunded
        CHECK (refunded_amount >= 0)
);
CREATE TABLE rental_deposit_holds (
    id BINARY(16) NOT NULL,
    contract_id BINARY(16) NOT NULL,
    checkout_id BINARY(16) NOT NULL,
    settlement_id BINARY(16) NOT NULL,
    amount BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
        ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT pk_rental_deposit_holds
        PRIMARY KEY (id),
    CONSTRAINT uq_deposit_hold_settlement
        UNIQUE (settlement_id),
    CONSTRAINT fk_deposit_hold_contract
        FOREIGN KEY (contract_id)
        REFERENCES rental_contracts(id),
    CONSTRAINT fk_deposit_hold_checkout
        FOREIGN KEY (checkout_id)
        REFERENCES checkout_settlements(id),
    CONSTRAINT chk_deposit_hold_amount
        CHECK (amount > 0),
    CONSTRAINT chk_deposit_hold_status
        CHECK (status IN ('HELD', 'APPLIED', 'RELEASED'))
);
CREATE TABLE rental_deposit_hold_receipts (
    id BINARY(16) NOT NULL,
    hold_id BINARY(16) NOT NULL,
    deposit_id BINARY(16) NOT NULL,
    amount BIGINT NOT NULL,
    CONSTRAINT pk_rental_deposit_hold_receipts
        PRIMARY KEY (id),
    CONSTRAINT uq_hold_receipt
        UNIQUE (hold_id, deposit_id),
    CONSTRAINT fk_hold_receipt_hold
        FOREIGN KEY (hold_id)
        REFERENCES rental_deposit_holds(id),
    CONSTRAINT fk_hold_receipt_deposit
        FOREIGN KEY (deposit_id)
        REFERENCES contract_deposits(id),
    CONSTRAINT chk_hold_receipt_amount
        CHECK (amount > 0)
);
CREATE TABLE rental_finance_operations (
    operation_id BINARY(16) NOT NULL,
    contract_id BINARY(16) NOT NULL,
    settlement_id BINARY(16) NOT NULL,
    ack_id BINARY(16) NOT NULL,
    operation_type VARCHAR(40) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    ack_payload JSON NOT NULL,
    committed_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT pk_rental_finance_operations
        PRIMARY KEY (operation_id),
    CONSTRAINT uq_finance_operation_ack
        UNIQUE (ack_id),
    CONSTRAINT fk_finance_operation_contract
        FOREIGN KEY (contract_id)
        REFERENCES rental_contracts(id)
);
CREATE TABLE rental_finance_completions (
    id BINARY(16) NOT NULL,
    contract_id BINARY(16) NOT NULL,
    checkout_id BINARY(16) NOT NULL,
    settlement_id BINARY(16) NOT NULL,
    operation_id BINARY(16) NOT NULL,
    completed_at DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT pk_rental_finance_completions
        PRIMARY KEY (id),
    CONSTRAINT uq_finance_completion_contract
        UNIQUE (contract_id),
    CONSTRAINT uq_finance_completion_settlement
        UNIQUE (settlement_id),
    CONSTRAINT uq_finance_completion_operation
        UNIQUE (operation_id),
    CONSTRAINT fk_finance_completion_contract
        FOREIGN KEY (contract_id)
        REFERENCES rental_contracts(id),
    CONSTRAINT fk_finance_completion_checkout
        FOREIGN KEY (checkout_id)
        REFERENCES checkout_settlements(id),
    CONSTRAINT fk_finance_completion_operation
        FOREIGN KEY (operation_id)
        REFERENCES rental_finance_operations(operation_id)
);