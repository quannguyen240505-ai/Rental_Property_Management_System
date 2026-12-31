ALTER TABLE rental_contracts
    ADD COLUMN creation_request_id BINARY(16) NULL,
    ADD CONSTRAINT uq_rental_contract_creation_request UNIQUE (room_id, creation_request_id);
