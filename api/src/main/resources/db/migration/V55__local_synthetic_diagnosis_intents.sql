ALTER TABLE diagnosis_creation_intents
    ADD COLUMN local_synthetic boolean NOT NULL DEFAULT false;

-- The session outlives its creation intent, including retries of a completed report.
ALTER TABLE realtime_sessions ADD COLUMN local_synthetic boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT local_synthetic_phone_only CHECK (NOT local_synthetic OR (purpose='DIAGNOSIS' AND mode='PHONE'));
