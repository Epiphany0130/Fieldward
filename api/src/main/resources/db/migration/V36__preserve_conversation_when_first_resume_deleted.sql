-- Keep the conversation and all its contents when its first resume is removed.
ALTER TABLE mentor_main_conversations
    DROP CONSTRAINT mentor_main_conversations_account_id_first_resume_version_fkey,
    ALTER COLUMN first_resume_version DROP NOT NULL,
    ADD CONSTRAINT mentor_main_conversations_account_id_first_resume_version_fkey
        FOREIGN KEY (account_id, first_resume_version)
        REFERENCES resume_versions (account_id, version)
        ON DELETE SET NULL (first_resume_version);

-- Retain a monotonic per-account high-water mark even when versions are deleted.
-- Seed from surviving versions and durable references, including orphaned references.
ALTER TABLE accounts ADD COLUMN resume_version_high_water BIGINT NOT NULL DEFAULT 0
    CHECK (resume_version_high_water >= 0);
UPDATE accounts a SET resume_version_high_water = GREATEST(
    COALESCE((SELECT MAX(v.version) FROM resume_versions v WHERE v.account_id = a.id), 0),
    COALESCE((SELECT MAX(p.resume_version) FROM personal_job_analyses p WHERE p.account_id = a.id), 0),
    COALESCE((SELECT LEAST(COALESCE(MAX(s.source_id::numeric), 0), 9223372036854775807)::bigint
              FROM mentor_generation_sources s JOIN mentor_main_conversations c ON c.id = s.conversation_id
              WHERE c.account_id = a.id AND s.source_type = 'RESUME'), 0)
);

CREATE FUNCTION record_resume_version_high_water() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE accounts SET resume_version_high_water = GREATEST(resume_version_high_water, NEW.version)
    WHERE id = NEW.account_id;
    RETURN NEW;
END;
$$;
CREATE TRIGGER resume_version_high_water_after_insert
    AFTER INSERT ON resume_versions FOR EACH ROW EXECUTE FUNCTION record_resume_version_high_water();
