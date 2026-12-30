CREATE TABLE payos_checkout_mapping (
    order_code BIGINT NOT NULL AUTO_INCREMENT,
    transaction_id CHAR(36) NOT NULL,
    create_attempted BOOLEAN NOT NULL DEFAULT FALSE,
    payment_link_id VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin NULL,
    checkout_url VARCHAR(2048) NULL,
    qr_payload TEXT NULL,
    PRIMARY KEY (order_code),
    UNIQUE KEY uk_payos_transaction (transaction_id),
    UNIQUE KEY uk_payos_link (payment_link_id),
    CONSTRAINT fk_payos_transaction FOREIGN KEY (transaction_id) REFERENCES payment_transactions (id)
);
