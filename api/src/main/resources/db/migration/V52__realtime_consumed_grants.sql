CREATE TABLE realtime_consumed_grants (
    grant_hash CHAR(64) PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES realtime_sessions(id) ON DELETE CASCADE,
    account_id BIGINT NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    expires_at BIGINT NOT NULL
);
CREATE INDEX realtime_consumed_grants_expiry ON realtime_consumed_grants(expires_at);
