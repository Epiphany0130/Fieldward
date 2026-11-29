CREATE TABLE interview_reports (
    session_id UUID PRIMARY KEY REFERENCES realtime_sessions(id) ON DELETE CASCADE,
    account_id BIGINT NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    request_id TEXT NOT NULL,
    report JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE interview_topic_chats (
    session_id UUID NOT NULL REFERENCES interview_reports(session_id) ON DELETE CASCADE,
    topic_index INTEGER NOT NULL CHECK (topic_index >= 0),
    side_chat_id BIGINT NOT NULL UNIQUE REFERENCES mentor_side_chats(id) ON DELETE CASCADE,
    PRIMARY KEY (session_id, topic_index)
);
