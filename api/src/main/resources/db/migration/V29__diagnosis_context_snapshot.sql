-- Existing sessions have no trustworthy start-time snapshot and cannot expose context.
ALTER TABLE diagnosis_session_context ADD COLUMN resume_snapshot TEXT;
ALTER TABLE diagnosis_session_context ADD COLUMN route_version INTEGER;
ALTER TABLE diagnosis_session_context ADD FOREIGN KEY (direction_id, route_version)
    REFERENCES career_route_versions(direction_id, version);
