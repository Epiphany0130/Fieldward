ALTER TABLE realtime_sessions DROP CONSTRAINT local_synthetic_phone_only,
    ADD CONSTRAINT local_synthetic_mode CHECK (
        NOT local_synthetic OR (purpose='DIAGNOSIS' AND mode='PHONE') OR purpose='INTERVIEW'
    );
