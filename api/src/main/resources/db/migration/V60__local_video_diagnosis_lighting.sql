ALTER TABLE realtime_sessions DROP CONSTRAINT local_synthetic_mode,
    ADD CONSTRAINT local_synthetic_mode CHECK (
        NOT local_synthetic OR (purpose IN ('DIAGNOSIS','INTERVIEW') AND mode IN ('PHONE','VIDEO'))
    ),
    ADD COLUMN local_diagnosis_lighting text CHECK (
        local_diagnosis_lighting IS NULL OR
        (local_synthetic AND purpose='DIAGNOSIS' AND mode='VIDEO'
         AND local_diagnosis_lighting IN ('DARK','BRIGHT','BACKLIT','EVEN'))
    );
