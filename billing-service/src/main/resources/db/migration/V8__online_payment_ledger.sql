ALTER TABLE invoice_payment_reservations
    DROP CHECK chk_reservation_resolution,
    MODIFY COLUMN status ENUM('RESERVED', 'CHECKOUT_STARTED', 'RELEASED', 'REJECTED', 'APPLIED') NOT NULL,
    ADD CONSTRAINT chk_reservation_resolution_v8 CHECK (
        (status IN ('RESERVED', 'CHECKOUT_STARTED') AND resolved_at IS NULL AND resolution_reason IS NULL)
        OR (status IN ('RELEASED', 'REJECTED', 'APPLIED') AND resolved_at IS NOT NULL AND resolution_reason IS NOT NULL)
    );

CREATE TABLE billing_online_payment_events (
    event_id CHAR(36) PRIMARY KEY,
    payment_transaction_id CHAR(36) NOT NULL,
    fingerprint BINARY(32) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);

CREATE TABLE billing_online_payment_decisions (
    payment_transaction_id CHAR(36) PRIMARY KEY,
    fingerprint BINARY(32) NOT NULL,
    application_id CHAR(36) NULL UNIQUE,
    rejection_reason VARCHAR(80) NULL,
    CONSTRAINT fk_online_decision_application FOREIGN KEY (application_id) REFERENCES payment_applications(id),
    CONSTRAINT chk_online_decision_outcome CHECK (application_id IS NULL OR rejection_reason IS NULL)
);

CREATE TABLE billing_online_payment_reconciliation (
    id CHAR(36) PRIMARY KEY,
    event_id CHAR(36) NOT NULL,
    payment_transaction_id CHAR(36) NOT NULL,
    invoice_id CHAR(36) NOT NULL,
    reservation_id CHAR(36) NULL,
    amount BIGINT NOT NULL,
    currency VARCHAR(12) NULL,
    provider_order_code BIGINT NOT NULL,
    payment_link_id VARCHAR(100) NULL,
    fingerprint BINARY(32) NOT NULL,
    reason VARCHAR(80) NOT NULL,
    status ENUM('OPEN') NOT NULL DEFAULT 'OPEN',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_online_reconciliation_observation UNIQUE (event_id, fingerprint, reason)
);
