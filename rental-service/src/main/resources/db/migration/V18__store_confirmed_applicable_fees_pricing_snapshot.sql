ALTER TABLE rental_contracts
    ADD COLUMN applicable_fees_pricing_snapshot JSON NULL,
    ADD CONSTRAINT chk_contract_confirmed_pricing_snapshot CHECK (
        applicable_fees_pricing_snapshot IS NULL
        OR (
            applicable_fees_status = 'CONFIRMED'
            AND JSON_TYPE(applicable_fees_pricing_snapshot) = 'OBJECT'
            AND JSON_CONTAINS_PATH(applicable_fees_pricing_snapshot, 'all',
                '$.propertyId', '$.currency', '$.policy.policyId', '$.policy.version', '$.policy.items') = 1
            AND JSON_TYPE(JSON_EXTRACT(applicable_fees_pricing_snapshot, '$.policy.items')) = 'ARRAY'
            AND JSON_LENGTH(applicable_fees_pricing_snapshot, '$.policy.items') = JSON_LENGTH(applicable_fees)
            AND COALESCE(JSON_EXTRACT(applicable_fees_pricing_snapshot, '$.policy.items[*].chargeCode'),
                JSON_ARRAY()) = applicable_fees
        )
    );
