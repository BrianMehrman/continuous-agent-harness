ALTER TABLE project_record
    ADD COLUMN reviewer_role_json TEXT,
    ADD COLUMN reviewer_role_sha256 TEXT CHECK (reviewer_role_sha256 ~ '^[0-9a-f]{64}$'),
    ADD CONSTRAINT project_reviewer_role_pair CHECK
        ((reviewer_role_json IS NULL) = (reviewer_role_sha256 IS NULL));
