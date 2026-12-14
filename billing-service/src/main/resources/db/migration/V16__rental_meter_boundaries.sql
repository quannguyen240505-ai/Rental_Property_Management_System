
CREATE TABLE room_utility_meters (
    id CHAR(36) PRIMARY KEY,
    property_id CHAR(36) NOT NULL,
    room_id CHAR(36) NOT NULL,
    utility_type VARCHAR(16) NOT NULL,
    serial_number VARCHAR(100) NOT NULL,
    installed_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_meter_installation (room_id, utility_type, installed_at)
);

CREATE TABLE rental_meter_readings (
    id CHAR(36) PRIMARY KEY,
    meter_id CHAR(36) NOT NULL,
    replacement_meter_id CHAR(36) NULL,
    measured_at DATETIME(3) NOT NULL,
    recorded_at DATETIME(3) NOT NULL,
    reading_value DECIMAL(12,3) NOT NULL,
    replacement_initial_value DECIMAL(12,3) NULL,
    evidence_url VARCHAR(100) NOT NULL UNIQUE,
    request_digest CHAR(64) NOT NULL,
    recorded_by CHAR(36) NOT NULL,
    revision INT NOT NULL,
    supersedes_id CHAR(36) NULL UNIQUE,
    reason VARCHAR(500) NULL,
    status VARCHAR(16) NOT NULL,
    verified_at DATETIME(3) NULL,
    verified_by CHAR(36) NULL,
    disputed_at DATETIME(3) NULL,
    disputed_by CHAR(36) NULL,
    dispute_reason VARCHAR(500) NULL,
    UNIQUE KEY uk_rental_meter_reading_revision (meter_id, measured_at, revision),
    CONSTRAINT fk_rental_reading_meter FOREIGN KEY (meter_id) REFERENCES room_utility_meters(id),
    CONSTRAINT fk_rental_replacement_meter FOREIGN KEY (replacement_meter_id) REFERENCES room_utility_meters(id),
    CONSTRAINT fk_rental_reading_revision FOREIGN KEY (supersedes_id) REFERENCES rental_meter_readings(id)
);
