CREATE TABLE personal_analysis_legacy_allowances (
    account_id bigint NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    job_version_id bigint NOT NULL REFERENCES job_versions(id) ON DELETE CASCADE,
    resume_version bigint NOT NULL,
    PRIMARY KEY (account_id, job_version_id, resume_version)
);
