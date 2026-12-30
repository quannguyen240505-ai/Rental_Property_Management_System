CREATE TABLE pricing_policies (
    id BINARY(16) NOT NULL,
    property_id BINARY(16) NOT NULL,
    version INT NOT NULL,
    effective_from DATE NOT NULL,
    effective_to DATE NULL,
    created_by BINARY(16) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT uq_pricing_version UNIQUE (property_id, version),
    CONSTRAINT uq_pricing_start UNIQUE (property_id, effective_from),
    CONSTRAINT fk_pricing_property FOREIGN KEY (property_id) REFERENCES properties(id) ON DELETE RESTRICT,
    CONSTRAINT chk_pricing_version CHECK (version > 0),
    CONSTRAINT chk_pricing_dates CHECK (effective_to IS NULL OR effective_to > effective_from)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE pricing_policy_items (
    policy_id BINARY(16) NOT NULL,
    charge_code VARCHAR(64) NOT NULL,
    line_type VARCHAR(32) NOT NULL,
    description VARCHAR(255) NOT NULL,
    unit VARCHAR(32) NOT NULL,
    unit_price BIGINT NOT NULL,
    PRIMARY KEY (policy_id, charge_code),
    CONSTRAINT fk_pricing_item_policy FOREIGN KEY (policy_id) REFERENCES pricing_policies(id) ON DELETE RESTRICT,
    CONSTRAINT chk_pricing_amount CHECK (unit_price >= 0),
    CONSTRAINT chk_pricing_type_unit CHECK (
        (line_type = 'ELECTRICITY' AND charge_code = 'ELECTRICITY' AND unit = 'KWH') OR
        (line_type = 'WATER' AND charge_code = 'WATER' AND unit = 'M3') OR
        (line_type IN ('SERVICE_FEE','OTHER') AND charge_code NOT IN ('ELECTRICITY','WATER','RENT') AND unit = 'ROOM_MONTH')
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
