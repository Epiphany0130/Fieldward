CREATE TABLE ai_provider_calls (
    id uuid PRIMARY KEY,
    model text NOT NULL,
    streaming boolean NOT NULL,
    usage_status text NOT NULL DEFAULT 'UNKNOWN' CHECK (usage_status IN ('UNKNOWN', 'KNOWN')),
    prompt_tokens bigint,
    completion_tokens bigint,
    total_tokens bigint,
    created_at timestamptz NOT NULL DEFAULT now(),
    usage_recorded_at timestamptz,
    CHECK ((usage_status = 'UNKNOWN' AND prompt_tokens IS NULL AND completion_tokens IS NULL AND total_tokens IS NULL)
        OR (usage_status = 'KNOWN' AND prompt_tokens >= 0 AND completion_tokens >= 0 AND total_tokens >= 0))
);
