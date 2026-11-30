CREATE TABLE challenge_reassessments (
    challenge_id bigint PRIMARY KEY REFERENCES capability_challenges(id) ON DELETE CASCADE,
    account_id bigint NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    evidence_id bigint NOT NULL REFERENCES capability_evidence(id),
    relation text CHECK (relation IN ('CONFLICTS', 'ALIGNS', 'UNCERTAIN')),
    claim_id uuid,
    lease_until timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz
);
ALTER TABLE capability_challenges ADD COLUMN parent_challenge_id bigint REFERENCES capability_challenges(id) ON DELETE CASCADE;
