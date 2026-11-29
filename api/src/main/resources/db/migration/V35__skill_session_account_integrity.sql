-- Preserve legacy rows for explicit repair while enforcing ownership for all new writes.
ALTER TABLE mentor_main_conversations
    ADD CONSTRAINT mentor_main_conversations_account_id_id_key UNIQUE (account_id, id);

ALTER TABLE career_skill_sessions
    ADD CONSTRAINT career_skill_sessions_conversation_owner_fk
    FOREIGN KEY (account_id, conversation_id)
    REFERENCES mentor_main_conversations (account_id, id) NOT VALID;
