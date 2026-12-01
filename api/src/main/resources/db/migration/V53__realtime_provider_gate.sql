CREATE TABLE realtime_provider_gate (
    session_id uuid NOT NULL REFERENCES realtime_sessions(id) ON DELETE CASCADE,
    segment integer NOT NULL CHECK (segment >= 0),
    state text NOT NULL CHECK (state IN ('NOT_STARTED', 'STARTED', 'ABORTED')),
    PRIMARY KEY (session_id, segment)
);
