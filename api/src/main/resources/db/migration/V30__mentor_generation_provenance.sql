-- Old turns and non-model-generated turns have no reliable input record.
ALTER TABLE mentor_turns ADD COLUMN provenance_status VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN'
    CHECK (provenance_status IN ('UNKNOWN', 'PARTIAL'));
ALTER TABLE mentor_main_conversations ADD COLUMN generation_epoch BIGINT NOT NULL DEFAULT 0
    CHECK (generation_epoch >= 0);

CREATE TABLE mentor_generation_contexts (
    conversation_id BIGINT NOT NULL,
    turn_id BIGINT NOT NULL,
    attempt INTEGER NOT NULL CHECK (attempt > 0),
    generation_epoch BIGINT NOT NULL CHECK (generation_epoch >= 0),
    PRIMARY KEY (conversation_id, turn_id, attempt),
    FOREIGN KEY (conversation_id, turn_id) REFERENCES mentor_turns (conversation_id, id) ON DELETE CASCADE
);

-- These are evidence of reads, not an assertion of complete lineage. Guidance
-- and derived artifacts are not yet tracked, so all recorded contexts remain PARTIAL.
CREATE TABLE mentor_generation_sources (
    conversation_id BIGINT NOT NULL,
    turn_id BIGINT NOT NULL,
    attempt INTEGER NOT NULL,
    source_type VARCHAR(16) NOT NULL CHECK (source_type IN ('TURN', 'NOTE', 'FILE', 'RESUME')),
    source_id BIGINT NOT NULL CHECK (source_id > 0),
    PRIMARY KEY (conversation_id, turn_id, attempt, source_type, source_id),
    FOREIGN KEY (conversation_id, turn_id, attempt)
        REFERENCES mentor_generation_contexts (conversation_id, turn_id, attempt) ON DELETE CASCADE
);
CREATE INDEX mentor_generation_sources_reverse_idx
    ON mentor_generation_sources (conversation_id, source_type, source_id);
