CREATE TABLE diagnosis_creation_intents (
    id uuid PRIMARY KEY,
    account_id bigint NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    expires_at timestamptz NOT NULL,
    state varchar(10) NOT NULL CHECK (state IN ('ISSUED','CONSUMED','CANCELLED'))
);
CREATE INDEX diagnosis_creation_intents_account ON diagnosis_creation_intents(account_id, expires_at);
CREATE INDEX diagnosis_creation_intents_expiry ON diagnosis_creation_intents(expires_at, id);
