ALTER TABLE project_projection
    ADD COLUMN spec_approved_sha256 TEXT CHECK (spec_approved_sha256 ~ '^[0-9a-f]{64}$'),
    ADD COLUMN plan_approved_sha256 TEXT CHECK (plan_approved_sha256 ~ '^[0-9a-f]{64}$');
