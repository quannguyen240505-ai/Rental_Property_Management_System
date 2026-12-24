-- Financial snapshots and historical occupancy are never automatically backfilled.
-- Each period requires an audited snapshot and an explicit occupancy certification.
CREATE TABLE billing_period_snapshots (
    id BINARY(16) NOT NULL,
    contract_id BINARY(16) NOT NULL,
    period_number INT NOT NULL,
    rent_amount BIGINT NOT NULL,
    terms_version INT NOT NULL,
    occupancy_certified BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT pk_billing_period_snapshots PRIMARY KEY (id),
    CONSTRAINT fk_billing_period_contract FOREIGN KEY (contract_id) REFERENCES rental_contracts(id) ON DELETE RESTRICT,
    CONSTRAINT uq_billing_period_contract_number UNIQUE (contract_id, period_number),
    CONSTRAINT chk_billing_period_number CHECK (period_number >= 1),
    CONSTRAINT chk_billing_period_rent CHECK (rent_amount >= 0),
    CONSTRAINT chk_billing_terms_version CHECK (terms_version >= 1)
);

CREATE TABLE contract_occupancy_intervals (
    id BINARY(16) NOT NULL,
    contract_id BINARY(16) NOT NULL,
    occupant_id BINARY(16) NOT NULL,
    is_primary BOOLEAN NOT NULL,
    occupied_from DATE NOT NULL,
    occupied_to_exclusive DATE NULL,
    CONSTRAINT pk_contract_occupancy_intervals PRIMARY KEY (id),
    CONSTRAINT fk_occupancy_contract FOREIGN KEY (contract_id) REFERENCES rental_contracts(id) ON DELETE RESTRICT,
    CONSTRAINT chk_occupancy_interval_dates CHECK (
        occupied_to_exclusive IS NULL OR occupied_to_exclusive > occupied_from
    ),
    INDEX idx_occupancy_contract_occupant (contract_id, occupant_id, occupied_from)
);
