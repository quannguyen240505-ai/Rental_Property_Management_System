ALTER TABLE contract_deposit_topups
    ADD COLUMN customer_confirmed_at DATETIME NULL,
    ADD INDEX idx_contract_topup_customer (customer_id, created_at, id);

ALTER TABLE contract_deposit_topup_audit
    MODIFY event_type ENUM('COLLECTED', 'OWNER_VERIFIED', 'CUSTOMER_CONFIRMATION') NOT NULL;
