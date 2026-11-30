CREATE TABLE job_condition_hints (
    account_id BIGINT NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    job_id BIGINT NOT NULL REFERENCES jobs(id) ON DELETE CASCADE,
    field VARCHAR(20) NOT NULL CHECK (field IN ('graduation','location','startTime','duration')),
    job_version BIGINT NOT NULL REFERENCES job_versions(id) ON DELETE CASCADE,
    job_text VARCHAR(200) NOT NULL,
    user_value VARCHAR(200) NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    PRIMARY KEY (account_id, job_id, field)
);
