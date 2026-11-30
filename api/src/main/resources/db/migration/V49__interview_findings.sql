ALTER TABLE interview_reports ADD COLUMN findings JSONB NOT NULL DEFAULT '[]'::jsonb;
