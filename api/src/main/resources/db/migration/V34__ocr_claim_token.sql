ALTER TABLE mentor_document_ocr ADD COLUMN claim_token UUID NOT NULL DEFAULT gen_random_uuid();

ALTER TABLE resume_uploads ADD COLUMN created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;
CREATE OR REPLACE VIEW mentor_pdf_scans AS
SELECT account_id, sha256, file_bytes, created_at FROM resume_uploads
WHERE content_type = 'application/pdf' AND extracted_text = ''
UNION ALL
SELECT conversation.account_id, file.sha256, file.file_bytes, file.created_at
FROM mentor_files file
JOIN mentor_main_conversations conversation ON conversation.id = file.conversation_id
WHERE file.content_type = 'application/pdf' AND file.extracted_text = '';
