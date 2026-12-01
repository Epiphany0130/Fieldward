CREATE TABLE interview_session_context (
    session_id uuid PRIMARY KEY REFERENCES realtime_sessions(id) ON DELETE CASCADE,
    account_id bigint NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    resume_version bigint NOT NULL,
    job_version_id bigint REFERENCES job_versions(id) ON DELETE CASCADE,
    direction_id text REFERENCES career_directions(id) ON DELETE CASCADE,
    FOREIGN KEY (account_id, resume_version) REFERENCES resume_versions(account_id, version) ON DELETE CASCADE,
    CHECK ((job_version_id IS NULL) <> (direction_id IS NULL))
);
