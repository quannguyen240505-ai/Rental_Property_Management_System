CREATE TABLE manual_payment_request_keys (
    idempotency_key CHAR(36) PRIMARY KEY,
    invoice_id CHAR(36) NOT NULL,
    CONSTRAINT fk_manual_payment_request_invoice FOREIGN KEY (invoice_id) REFERENCES invoices(id)
);
