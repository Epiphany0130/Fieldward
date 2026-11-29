CREATE TABLE personal_analysis_scan_cursor (
    id boolean PRIMARY KEY DEFAULT true CHECK (id),
    last_account bigint NOT NULL DEFAULT 0
);
INSERT INTO personal_analysis_scan_cursor(id) VALUES (true);
CREATE TABLE personal_analysis_account_cursor (
    account_id bigint PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE,
    last_version bigint NOT NULL DEFAULT 0
);
