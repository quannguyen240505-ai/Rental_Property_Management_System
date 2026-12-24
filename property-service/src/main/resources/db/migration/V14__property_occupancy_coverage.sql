-- Empty by design. V12 does not establish historical completeness.
-- A verified row may be inserted only after the documented reconciliation procedure.
CREATE TABLE property_occupancy_coverage (
    property_id BINARY(16) NOT NULL PRIMARY KEY,
    coverage_from VARCHAR(40) NOT NULL,
    cutover_at VARCHAR(40) NOT NULL,
    reconciled_at VARCHAR(40) NOT NULL,
    attestation_id CHAR(36) NOT NULL,
    state VARCHAR(16) NOT NULL,
    CONSTRAINT fk_occupancy_coverage_property FOREIGN KEY (property_id)
        REFERENCES properties(id) ON DELETE RESTRICT,
    CONSTRAINT uq_occupancy_coverage_attestation UNIQUE (attestation_id),
    CONSTRAINT chk_occupancy_coverage_state CHECK (state IN ('VERIFIED','REVOKED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE INDEX ix_occupancy_history_property ON room_occupancy_history(property_id);
CREATE INDEX ix_lifecycle_operations_property ON room_lifecycle_operations(property_id);
