-- First publications have no previous policy and may omit a change reason.
-- Preserve all existing version-2+ constraints and rows.
ALTER TABLE pricing_change_outbox
    MODIFY COLUMN previous_policy_id BINARY(16) NULL,
    MODIFY COLUMN change_reason VARCHAR(500) NULL,
    DROP CHECK chk_pricing_outbox_version,
    ADD CONSTRAINT chk_pricing_outbox_version CHECK (
        (policy_version = 1 AND previous_policy_id IS NULL)
        OR (policy_version > 1 AND previous_policy_id IS NOT NULL AND change_reason IS NOT NULL)
    );
