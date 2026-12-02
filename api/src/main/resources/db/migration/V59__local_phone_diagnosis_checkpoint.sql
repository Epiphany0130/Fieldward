ALTER TABLE realtime_sessions ADD COLUMN local_diagnosis_question text CHECK (
    local_diagnosis_question IS NULL OR (
        local_synthetic AND purpose='DIAGNOSIS' AND mode='PHONE'
        AND length(local_diagnosis_question) BETWEEN 1 AND 300
    )
);
