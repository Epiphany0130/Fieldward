ALTER TABLE diagnosis_session_context ADD COLUMN resume_version bigint;

-- Ordinary signed-in calls store the current question and compact evidence between turns.
CREATE TABLE desktop_diagnoses (
    session_id uuid PRIMARY KEY REFERENCES realtime_sessions(id) ON DELETE CASCADE,
    state jsonb NOT NULL,
    consent_at timestamptz NOT NULL DEFAULT now()
);

-- A committed operation id survives a lost model response and prevents silent redispatch.
CREATE TABLE desktop_diagnosis_dispatches (
    session_id uuid NOT NULL REFERENCES desktop_diagnoses(session_id) ON DELETE CASCADE,
    request_id uuid NOT NULL,
    lease_until timestamptz,
    PRIMARY KEY (session_id,request_id)
);
