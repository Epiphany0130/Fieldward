ALTER TABLE realtime_sessions ADD COLUMN diagnosis_epoch BIGINT NOT NULL DEFAULT 0 CHECK (diagnosis_epoch >= 0);
