-- Rental stores handover facts, not Finance's settlement amounts.
-- Existing historical settlement records retain their stored values.
ALTER TABLE checkout_settlements
    MODIFY COLUMN applied_deposit BIGINT NULL,
    MODIFY COLUMN deduction_amount BIGINT NULL,
    MODIFY COLUMN refund_due BIGINT NULL;