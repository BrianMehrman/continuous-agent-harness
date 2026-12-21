-- A revised spec or plan gets a new review gate identity, not a retry of the old one.
ALTER TABLE project_review_invocation
    ADD COLUMN gate_version INTEGER NOT NULL DEFAULT 1 CHECK (gate_version > 0);

DROP INDEX project_review_gate_retry;
CREATE UNIQUE INDEX project_review_gate_retry ON project_review_invocation
    (project_id,gate,gate_version,coalesce(step_id,''),coalesce(developer_attempt,0),retry);

-- Verdicts and attempts must refer to a review of this Project and exact input.
ALTER TABLE project_review_invocation
    ADD CONSTRAINT project_review_invocation_identity
    UNIQUE (invocation_id,project_id,input_sha256);

ALTER TABLE project_review_verdict
    ADD CONSTRAINT project_review_verdict_identity
    FOREIGN KEY (invocation_id,project_id,input_sha256)
    REFERENCES project_review_invocation(invocation_id,project_id,input_sha256);

ALTER TABLE project_review_invocation
    ADD CONSTRAINT project_review_invocation_project_pair
    UNIQUE (invocation_id,project_id);

ALTER TABLE project_step_attempt
    ADD CONSTRAINT project_step_attempt_review_project
    FOREIGN KEY (review_invocation_id,project_id)
    REFERENCES project_review_invocation(invocation_id,project_id);
