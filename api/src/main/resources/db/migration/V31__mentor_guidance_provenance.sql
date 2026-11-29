ALTER TABLE mentor_generation_sources DROP CONSTRAINT mentor_generation_sources_source_type_check;
ALTER TABLE mentor_generation_sources DROP CONSTRAINT mentor_generation_sources_source_id_check;
ALTER TABLE mentor_generation_sources ALTER COLUMN source_id TYPE TEXT USING source_id::text;
ALTER TABLE mentor_generation_sources ADD CONSTRAINT mentor_generation_sources_source_type_check
    CHECK (source_type IN ('TURN', 'NOTE', 'FILE', 'RESUME', 'ASSESSMENT', 'SKILL_SESSION', 'INTERVIEW', 'LEARNING'));
ALTER TABLE mentor_generation_sources ADD CONSTRAINT mentor_generation_sources_source_id_check
    CHECK (length(source_id) BETWEEN 1 AND 200 AND
        (CASE WHEN source_type IN ('TURN', 'NOTE', 'FILE', 'RESUME', 'ASSESSMENT', 'SKILL_SESSION')
              THEN source_id ~ '^[1-9][0-9]*$'
              WHEN source_type = 'INTERVIEW' THEN source_id ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
              ELSE TRUE END));
