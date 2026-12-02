ALTER TABLE direction_change_proposals
    ADD COLUMN chat_turn_id bigint UNIQUE REFERENCES mentor_turns(id) ON DELETE CASCADE,
    ADD COLUMN cancelled_at timestamptz;
