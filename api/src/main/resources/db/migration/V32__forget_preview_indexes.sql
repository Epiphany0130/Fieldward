CREATE INDEX mentor_files_conversation_sha_idx ON mentor_files (conversation_id, sha256);
CREATE INDEX resume_uploads_account_sha_idx ON resume_uploads (account_id, sha256);
