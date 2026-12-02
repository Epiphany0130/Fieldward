-- Desktop calls occupy an attempt before dispatch. Existing records keep their original timing.
ALTER TABLE ai_provider_calls ADD COLUMN dispatch_started_at timestamptz;
CREATE INDEX ai_provider_desktop_attempt_window
    ON ai_provider_calls (account_id, operation, created_at)
    WHERE operation IN ('DESKTOP_DIAGNOSIS','STUDENT_INTERVIEW');
