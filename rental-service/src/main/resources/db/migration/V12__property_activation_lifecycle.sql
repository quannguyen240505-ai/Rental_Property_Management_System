CREATE TABLE rental_property_activation_intents (
    operation_id BINARY(16) NOT NULL,
    contract_id BINARY(16) NOT NULL,
    property_id BINARY(16) NOT NULL,
    room_id BINARY(16) NOT NULL,
    occupancy_id BINARY(16) NOT NULL,
    tenant_user_id BINARY(16) NOT NULL,
    hold_id BINARY(16) NULL,
    contract_version BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    acknowledged_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (operation_id),
    CONSTRAINT uq_activation_intent_contract
        UNIQUE (contract_id),
    CONSTRAINT uq_activation_intent_occupancy
        UNIQUE (occupancy_id),
    CONSTRAINT fk_activation_intent_contract
        FOREIGN KEY (contract_id)
        REFERENCES rental_contracts(id),
    CONSTRAINT chk_activation_intent_status
        CHECK (status IN (
            'PENDING',
            'ACKNOWLEDGED'
        )),
    INDEX idx_activation_room_status (room_id, status)
);
ALTER TABLE rental_property_release_intents
    ADD COLUMN property_id BINARY(16) NULL,
    ADD COLUMN occupancy_id BINARY(16) NULL,
    ADD COLUMN acknowledged_at DATETIME(6) NULL;
