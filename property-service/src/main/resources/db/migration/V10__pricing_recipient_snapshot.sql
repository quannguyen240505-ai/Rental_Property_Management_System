-- Existing V9 intents remain pending. No recipient is guessed or backfilled.
ALTER TABLE pricing_change_outbox
    ADD COLUMN attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN available_at DATETIME(6) NOT NULL DEFAULT (UTC_TIMESTAMP(6)),
    ADD COLUMN lease_token CHAR(36) NULL,
    ADD COLUMN last_failure VARCHAR(32) NULL,
    ADD COLUMN snapshot_at DATETIME(6) NULL,
    ADD INDEX ix_pricing_recipient_claim (status, available_at, id);

CREATE TABLE pricing_notification_delivery (
    event_id CHAR(36) PRIMARY KEY,
    intent_id BINARY(16) NOT NULL,
    recipient_user_id BINARY(16) NOT NULL,
    body BLOB NOT NULL,
    status ENUM('READY','LEASED','PUBLISHED','FAILED') NOT NULL DEFAULT 'READY',
    attempts INT NOT NULL DEFAULT 0,
    available_at DATETIME(6) NOT NULL DEFAULT (UTC_TIMESTAMP(6)),
    lease_token CHAR(36) NULL,
    last_failure VARCHAR(32) NULL,
    published_at DATETIME(6) NULL,
    CONSTRAINT fk_pricing_delivery_intent FOREIGN KEY (intent_id)
        REFERENCES pricing_change_outbox(id) ON DELETE RESTRICT,
    CONSTRAINT uq_pricing_delivery_recipient UNIQUE (intent_id, recipient_user_id),
    CONSTRAINT chk_pricing_delivery_body CHECK (OCTET_LENGTH(body) BETWEEN 1 AND 16384),
    INDEX ix_pricing_delivery_claim (status, available_at, event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
