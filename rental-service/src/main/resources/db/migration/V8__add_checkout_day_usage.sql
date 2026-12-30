-- Preserve NULL for legacy checkout records with unknown day usage.
ALTER TABLE checkout_settlements
    ADD COLUMN used_room_on_checkout_date BOOLEAN NULL;