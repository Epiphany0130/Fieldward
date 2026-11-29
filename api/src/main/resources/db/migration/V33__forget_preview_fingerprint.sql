-- Old proposals cannot be confirmed because they have no trustworthy preview fingerprint.
ALTER TABLE mentor_forget_requests ADD COLUMN preview_fingerprint VARCHAR(64);
