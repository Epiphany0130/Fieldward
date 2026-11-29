CREATE TABLE personal_job_analyses (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id bigint NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    job_version_id bigint NOT NULL REFERENCES job_versions(id) ON DELETE CASCADE,
    resume_version bigint NOT NULL DEFAULT 0,
    evidence_version text NOT NULL,
    status text NOT NULL CHECK (status IN ('PROCESSING','READY','FAILED')),
    attempt integer NOT NULL DEFAULT 1,
    claim_id uuid,
    lease_until timestamptz,
    result jsonb,
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(account_id,job_version_id,resume_version,evidence_version),
    CHECK ((status='PROCESSING') = (claim_id IS NOT NULL AND lease_until IS NOT NULL)),
    CHECK ((status='READY') = (result IS NOT NULL))
);
CREATE INDEX personal_job_analysis_budget ON personal_job_analyses(account_id,updated_at);
CREATE TABLE personal_job_analysis_attempts (
    claim_id uuid PRIMARY KEY,
    account_id bigint NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX personal_job_analysis_attempts_budget ON personal_job_analysis_attempts(account_id,created_at);
