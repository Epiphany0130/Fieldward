ALTER TABLE credit_reservations ADD CONSTRAINT credit_reservations_request_account_unique UNIQUE (request_id, account_id);
ALTER TABLE ai_provider_calls
    ADD COLUMN account_id bigint REFERENCES accounts(id) ON DELETE CASCADE,
    ADD COLUMN operation text,
    ADD COLUMN request_id text,
    ADD COLUMN reservation_id text,
    ADD CONSTRAINT ai_provider_calls_reservation_owner FOREIGN KEY (reservation_id, account_id)
        REFERENCES credit_reservations(request_id, account_id) ON DELETE SET NULL (reservation_id),
    ADD CONSTRAINT ai_provider_calls_reservation_requires_account CHECK (reservation_id IS NULL OR account_id IS NOT NULL);
