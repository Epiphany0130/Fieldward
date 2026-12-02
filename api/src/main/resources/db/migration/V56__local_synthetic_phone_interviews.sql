ALTER TABLE realtime_sessions DROP CONSTRAINT local_synthetic_phone_only,
    ADD CONSTRAINT local_synthetic_phone_only CHECK (
        NOT local_synthetic OR (purpose IN ('DIAGNOSIS', 'INTERVIEW') AND mode='PHONE')
    );
CREATE UNIQUE INDEX local_interview_active_owner ON realtime_sessions(account_id)
    WHERE local_synthetic AND purpose='INTERVIEW' AND status='ACTIVE';
