-- Preserve historical rows and the applied V7 checksum.
ALTER TABLE pricing_policies ADD COLUMN change_reason VARCHAR(500) NULL;

ALTER TABLE pricing_policy_items
    DROP CHECK chk_pricing_type_unit,
    ADD CONSTRAINT chk_pricing_type_unit_v8 CHECK (
        (line_type = 'ELECTRICITY' AND charge_code = 'ELECTRICITY' AND unit = 'KWH') OR
        (line_type = 'WATER' AND charge_code = 'WATER' AND unit = 'M3') OR
        (line_type IN ('SERVICE_FEE','OTHER') AND charge_code NOT IN ('ELECTRICITY','WATER','RENT')
            AND unit IN ('ROOM_MONTH','PERSON_MONTH'))
    );
