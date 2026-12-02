ALTER TABLE realtime_sessions ADD COLUMN student_interview boolean NOT NULL DEFAULT false;
CREATE UNIQUE INDEX student_interview_active_owner ON realtime_sessions(account_id)
    WHERE student_interview AND status='ACTIVE';

CREATE TABLE student_interview_turns (
    session_id uuid NOT NULL REFERENCES interview_session_context(session_id) ON DELETE CASCADE,
    ordinal smallint NOT NULL CHECK (ordinal BETWEEN 0 AND 2),
    points varchar(500) NOT NULL,
    question varchar(500),
    feedback varchar(500),
    ready boolean NOT NULL DEFAULT false,
    PRIMARY KEY (session_id, ordinal)
);
