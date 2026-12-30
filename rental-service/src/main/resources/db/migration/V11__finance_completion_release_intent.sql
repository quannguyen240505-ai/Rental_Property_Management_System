CREATE TABLE rental_property_release_intents (
    operation_id BINARY(16) NOT NULL,
    contract_id BINARY(16) NOT NULL,
    room_id BINARY(16) NOT NULL,
    finance_operation_id BINARY(16) NOT NULL,
    status VARCHAR(32) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (operation_id),
    CONSTRAINT uq_release_intent_contract
        UNIQUE (contract_id),
    CONSTRAINT uq_release_intent_finance_operation
        UNIQUE (finance_operation_id),
    CONSTRAINT fk_release_intent_contract
        FOREIGN KEY (contract_id)
        REFERENCES rental_contracts(id),
    CONSTRAINT fk_release_intent_finance_operation
        FOREIGN KEY (finance_operation_id)
        REFERENCES rental_finance_operations(operation_id),
    CONSTRAINT chk_release_intent_status
        CHECK (status IN (
            'AWAITING_OCCUPANCY_IDENTITY',
            'PENDING',
            'ACKNOWLEDGED'
        ))
);
