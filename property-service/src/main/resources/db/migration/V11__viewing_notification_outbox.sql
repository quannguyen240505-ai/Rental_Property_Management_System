-- Durable notification delivery for viewing transitions; separate from pricing intents.
CREATE TABLE viewing_notification_outbox (
    id CHAR(36) PRIMARY KEY,
    viewing_id CHAR(36) NOT NULL,
    recipient_key VARCHAR(36) NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    occurred_at VARCHAR(40) NOT NULL,
    title VARCHAR(160) NOT NULL,
    message VARCHAR(1000) NOT NULL,
    event_id CHAR(36) NULL,
    body BLOB NULL,
    status ENUM('READY','LEASED','PUBLISHED','FAILED') NOT NULL DEFAULT 'READY',
    attempts INT NOT NULL DEFAULT 0,
    available_at DATETIME(6) NOT NULL DEFAULT (UTC_TIMESTAMP(6)),
    lease_token CHAR(36) NULL,
    last_failure VARCHAR(32) NULL,
    published_at DATETIME(6) NULL,
    UNIQUE KEY uq_viewing_notice (viewing_id, event_type, recipient_key),
    INDEX ix_viewing_notice_claim (status, available_at, id),
    CHECK ((event_id IS NULL AND body IS NULL AND recipient_key = 'OWNER') OR
           (event_id IS NOT NULL AND body IS NOT NULL AND OCTET_LENGTH(body) BETWEEN 1 AND 16384))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
