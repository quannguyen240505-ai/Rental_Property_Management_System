CREATE TABLE pricing_change_outbox (
    id BINARY(16) NOT NULL,
    property_id BINARY(16) NOT NULL,
    previous_policy_id BINARY(16) NOT NULL,
    policy_id BINARY(16) NOT NULL,
    policy_version INT NOT NULL,
    effective_from DATE NOT NULL,
    change_reason VARCHAR(500) NOT NULL,
    occurred_at DATETIME(6) NOT NULL,
    status VARCHAR(32) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uq_pricing_outbox_policy UNIQUE (policy_id),
    CONSTRAINT fk_pricing_outbox_property FOREIGN KEY (property_id) REFERENCES properties(id) ON DELETE RESTRICT,
    CONSTRAINT fk_pricing_outbox_previous FOREIGN KEY (previous_policy_id) REFERENCES pricing_policies(id) ON DELETE RESTRICT,
    CONSTRAINT fk_pricing_outbox_policy FOREIGN KEY (policy_id) REFERENCES pricing_policies(id) ON DELETE RESTRICT,
    CONSTRAINT chk_pricing_outbox_version CHECK (policy_version > 1),
    INDEX ix_pricing_outbox_status_time (status, occurred_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
