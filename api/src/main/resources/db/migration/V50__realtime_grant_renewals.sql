CREATE TABLE realtime_grant_renewals (
    grant_hash char(64) PRIMARY KEY,
    session_id uuid NOT NULL REFERENCES realtime_sessions(id),
    account_id bigint NOT NULL REFERENCES accounts(id),
    nonce uuid NOT NULL,
    expires_at bigint NOT NULL,
    old_expires_at bigint NOT NULL
);
CREATE INDEX realtime_grant_renewals_expiry ON realtime_grant_renewals(old_expires_at);
