-- Fail before changing the invoice table if the V5 data violates replacement invariants.
CREATE TEMPORARY TABLE billing_v6_replacement_preflight (
    duplicate_active INT NOT NULL,
    invalid_cancellation INT NOT NULL,
    CONSTRAINT v6_duplicate_active_invoice CHECK (duplicate_active = 0),
    CONSTRAINT v6_cancelled_invoice_was_issued_or_has_payments CHECK (invalid_cancellation = 0)
);

INSERT INTO billing_v6_replacement_preflight
SELECT EXISTS (
    SELECT 1 FROM invoices WHERE status <> 'CANCELLED'
    GROUP BY contract_id, billing_period HAVING COUNT(*) > 1
), EXISTS (
    SELECT 1 FROM invoices i WHERE i.status = 'CANCELLED' AND (
        i.issue_date IS NOT NULL OR i.paid_amount <> 0
        OR EXISTS (SELECT 1 FROM payment_applications p WHERE p.invoice_id = i.id)
        OR EXISTS (SELECT 1 FROM invoice_payment_extensions e WHERE e.invoice_id = i.id)
    )
);

DROP TEMPORARY TABLE billing_v6_replacement_preflight;

ALTER TABLE invoices
    ADD COLUMN replaces_invoice_id CHAR(36) NULL,
    ADD COLUMN active_billing_period CHAR(7) GENERATED ALWAYS AS
        (CASE WHEN status <> 'CANCELLED' THEN billing_period END) STORED,
    ADD CONSTRAINT uk_invoice_active_contract_period UNIQUE (contract_id, active_billing_period),
    ADD CONSTRAINT uk_invoice_replaces UNIQUE (replaces_invoice_id),
    ADD CONSTRAINT fk_invoice_replaces FOREIGN KEY (replaces_invoice_id) REFERENCES invoices(id),
    ADD INDEX idx_invoice_contract_period (contract_id, billing_period),
    DROP INDEX uk_invoice_contract_period;
