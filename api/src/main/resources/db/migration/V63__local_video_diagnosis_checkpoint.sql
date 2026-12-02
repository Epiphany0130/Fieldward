-- V59 limited the saved question to telephone sessions. Keep the same scope and size for local video.
ALTER TABLE realtime_sessions DROP CONSTRAINT realtime_sessions_check,
    ADD CONSTRAINT local_diagnosis_checkpoint_question CHECK (
        local_diagnosis_question IS NULL OR (
            local_synthetic AND purpose='DIAGNOSIS' AND mode IN ('PHONE','VIDEO')
            AND length(local_diagnosis_question) BETWEEN 1 AND 300
        )
    );
