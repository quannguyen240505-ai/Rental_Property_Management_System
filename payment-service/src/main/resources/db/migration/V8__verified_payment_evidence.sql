CREATE TABLE payment_webhook_inbox (
    id CHAR(36) PRIMARY KEY,
    provider VARCHAR(50) NOT NULL,
    payment_transaction_id CHAR(36) NULL,
    order_code BIGINT NOT NULL,
    payment_link_id VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    provider_reference VARCHAR(120) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    dedupe_key VARCHAR(140) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    amount BIGINT NOT NULL,
    currency CHAR(3) NOT NULL,
    fingerprint CHAR(64) CHARACTER SET ascii NOT NULL,
    received_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    status ENUM('READY','PROCESSING','DONE','MANUAL') NOT NULL DEFAULT 'READY',
    attempt_count INT NOT NULL DEFAULT 0,
    last_attempt_at DATETIME(6) NULL,
    next_retry_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    lease_token CHAR(36) NULL,
    lease_until DATETIME(6) NULL,
    processed_at DATETIME(6) NULL,
    last_error VARCHAR(80) NULL,
    UNIQUE KEY uk_inbox_transfer (provider, dedupe_key),
    KEY ix_inbox_due (status, next_retry_at),
    KEY ix_inbox_lease (status, lease_until),
    CONSTRAINT fk_inbox_payment FOREIGN KEY (payment_transaction_id) REFERENCES payment_transactions(id)
);

CREATE TABLE payment_inquiry_jobs (
    id CHAR(36) PRIMARY KEY,
    status ENUM('READY','PROCESSING','DONE','MANUAL') NOT NULL DEFAULT 'READY',
    attempt_count INT NOT NULL DEFAULT 0,
    last_attempt_at DATETIME(6) NULL,
    next_retry_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    lease_token CHAR(36) NULL,
    lease_until DATETIME(6) NULL,
    processed_at DATETIME(6) NULL,
    last_error VARCHAR(80) NULL,
    KEY ix_inquiry_due (status, next_retry_at),
    KEY ix_inquiry_lease (status, lease_until),
    CONSTRAINT fk_inquiry_payment FOREIGN KEY (id) REFERENCES payment_transactions(id)
);

CREATE TABLE payment_verification_outbox (
    id CHAR(36) PRIMARY KEY,
    payment_transaction_id CHAR(36) NOT NULL,
    event_type VARCHAR(50) NOT NULL,
    schema_version INT NOT NULL,
    payload JSON NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    status ENUM('READY','PROCESSING','DONE','MANUAL') NOT NULL DEFAULT 'READY',
    attempt_count INT NOT NULL DEFAULT 0,
    last_attempt_at DATETIME(6) NULL,
    next_retry_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    lease_token CHAR(36) NULL,
    lease_until DATETIME(6) NULL,
    processed_at DATETIME(6) NULL,
    last_error VARCHAR(80) NULL,
    UNIQUE KEY uk_payment_outbox_event (payment_transaction_id, event_type),
    KEY ix_outbox_due (status, next_retry_at),
    KEY ix_outbox_lease (status, lease_until),
    CONSTRAINT fk_outbox_payment FOREIGN KEY (payment_transaction_id) REFERENCES payment_transactions(id)
);

CREATE TABLE payment_reconciliation_cases (
    id CHAR(36) PRIMARY KEY,
    payment_transaction_id CHAR(36) NOT NULL,
    reason VARCHAR(80) NOT NULL,
    observation_key VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    order_code BIGINT NULL,
    payment_link_id VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin NULL,
    provider_reference VARCHAR(120) CHARACTER SET ascii COLLATE ascii_bin NULL,
    amount_received BIGINT NULL,
    currency CHAR(3) NULL,
    provider_status VARCHAR(40) NULL,
    status ENUM('OPEN') NOT NULL DEFAULT 'OPEN',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_reconciliation_observation (payment_transaction_id, reason, observation_key),
    CONSTRAINT fk_reconciliation_payment FOREIGN KEY (payment_transaction_id) REFERENCES payment_transactions(id)
);
