CREATE TABLE billing_notification_outbox (
    event_id CHAR(36) PRIMARY KEY,
    body BLOB NOT NULL,
    status ENUM('READY', 'LEASED', 'PUBLISHED', 'FAILED') NOT NULL DEFAULT 'READY',
    attempts INT NOT NULL DEFAULT 0,
    available_at DATETIME(6) NOT NULL DEFAULT (UTC_TIMESTAMP(6)),
    lease_token CHAR(36),
    last_failure VARCHAR(32),
    created_at DATETIME(6) NOT NULL DEFAULT (UTC_TIMESTAMP(6)),
    published_at DATETIME(6),
    CONSTRAINT chk_billing_notification_body_size CHECK (OCTET_LENGTH(body) BETWEEN 1 AND 16384),
    INDEX ix_billing_notification_claim (status, available_at, event_id)
) ENGINE=InnoDB;
