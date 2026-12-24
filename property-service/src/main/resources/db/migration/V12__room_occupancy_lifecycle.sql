-- Reserve V11 for viewing notification. Integrate V11 before V12 on shared databases.
ALTER TABLE room_holds DROP CHECK chk_room_holds_status,
    ADD CONSTRAINT chk_room_holds_status CHECK (status IN
    ('PENDING_VERIFICATION','APPROVED','EXPIRED','CANCELLED','CONSUMED'));

-- UUIDs stored as canonical ASCII text in this ledger; references across services are not FKs.
CREATE TABLE room_occupancy_history (
    occupancy_id CHAR(36) PRIMARY KEY,
    contract_id CHAR(36) NOT NULL,
    property_id CHAR(36) NOT NULL,
    room_id CHAR(36) NOT NULL,
    tenant_user_id CHAR(36) NOT NULL,
    hold_id CHAR(36) NULL,
    occupied_at VARCHAR(40) NOT NULL,
    released_at VARCHAR(40) NULL,
    active_room_id CHAR(36) GENERATED ALWAYS AS
        (CASE WHEN released_at IS NULL THEN room_id ELSE NULL END) STORED,
    UNIQUE KEY uq_occupancy_contract (contract_id),
    UNIQUE KEY uq_occupancy_hold (hold_id),
    UNIQUE KEY uq_occupancy_active_room (active_room_id),
    INDEX ix_occupancy_room_history (room_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;

CREATE TABLE room_lifecycle_operations (
    operation_id CHAR(36) PRIMARY KEY,
    operation_type VARCHAR(8) NOT NULL,
    contract_id CHAR(36) NOT NULL,
    property_id CHAR(36) NOT NULL,
    room_id CHAR(36) NOT NULL,
    occupancy_id CHAR(36) NOT NULL,
    tenant_user_id CHAR(36) NULL,
    hold_id CHAR(36) NULL,
    room_status VARCHAR(32) NOT NULL,
    applied_at VARCHAR(40) NOT NULL,
    CONSTRAINT fk_lifecycle_occupancy FOREIGN KEY (occupancy_id)
        REFERENCES room_occupancy_history(occupancy_id) ON DELETE RESTRICT,
    CONSTRAINT chk_lifecycle_operation CHECK (
        (operation_type='OCCUPY' AND room_status='OCCUPIED' AND tenant_user_id IS NOT NULL)
        OR (operation_type='RELEASE' AND room_status='AVAILABLE' AND tenant_user_id IS NULL AND hold_id IS NULL)),
    INDEX ix_lifecycle_room (room_id)
) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin;
