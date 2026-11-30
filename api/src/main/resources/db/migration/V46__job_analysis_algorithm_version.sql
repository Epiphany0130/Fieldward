ALTER TABLE personal_job_analyses ADD COLUMN algorithm_version integer NOT NULL DEFAULT 1;
ALTER TABLE personal_job_analyses ADD COLUMN free_upgrade boolean NOT NULL DEFAULT false;
