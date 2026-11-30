CREATE TABLE diagnosis_operations (
    operation_id UUID PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES realtime_sessions(id) ON DELETE CASCADE,
    account_id BIGINT NOT NULL,
    epoch BIGINT,
    cancelled BOOLEAN NOT NULL DEFAULT FALSE,
    CHECK (epoch IS NOT NULL OR cancelled)
);
