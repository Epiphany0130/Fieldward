ALTER TABLE realtime_sessions DROP CONSTRAINT realtime_sessions_purpose_check;
ALTER TABLE realtime_sessions ADD CHECK (purpose IN ('DIAGNOSIS','INTERVIEW','SKILLS','LEARNING'));
ALTER TABLE realtime_sessions ADD COLUMN learning_side_id bigint REFERENCES learning_topic_chats(side_chat_id) ON DELETE SET NULL;
CREATE UNIQUE INDEX realtime_one_active_learning_call ON realtime_sessions(account_id)
    WHERE purpose='LEARNING' AND status='ACTIVE';
CREATE INDEX realtime_learning_cleanup ON realtime_sessions(account_id,updated_at)
    WHERE local_synthetic AND purpose='LEARNING' AND status IN ('ACTIVE','PAUSED');
ALTER TABLE realtime_sessions DROP CONSTRAINT local_synthetic_mode,
    ADD CONSTRAINT local_synthetic_mode CHECK (
        NOT local_synthetic OR (purpose IN ('DIAGNOSIS','INTERVIEW','LEARNING') AND mode IN ('PHONE','VIDEO'))
    );
