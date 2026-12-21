-- Project documents and execution records are immutable; the projection is rebuildable.
CREATE TABLE project_record (
    project_id TEXT PRIMARY KEY,
    creation_command_id TEXT NOT NULL UNIQUE,
    creation_sha256 TEXT NOT NULL CHECK (creation_sha256 ~ '^[0-9a-f]{64}$'),
    goal TEXT NOT NULL CHECK (length(goal) BETWEEN 1 AND 16000),
    base_commit TEXT NOT NULL CHECK (base_commit ~ '^[0-9a-f]{40}$'),
    seed_sha256 TEXT NOT NULL REFERENCES workspace_snapshot(sha256),
    mode TEXT NOT NULL CHECK (mode IN ('AGENT','HUMAN')),
    version BIGINT NOT NULL DEFAULT 1 CHECK (version > 0),
    spec_version INTEGER NOT NULL DEFAULT 1 CHECK (spec_version > 0),
    plan_version INTEGER NOT NULL DEFAULT 1 CHECK (plan_version > 0),
    accepted_sha256 TEXT NOT NULL REFERENCES workspace_snapshot(sha256),
    terms_json JSONB CHECK (terms_json IS NULL OR jsonb_typeof(terms_json) = 'object'),
    frozen_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE project_spec_version (
    project_id TEXT NOT NULL REFERENCES project_record(project_id),
    version INTEGER NOT NULL CHECK (version > 0),
    sha256 TEXT NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    content TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (project_id,version)
);

CREATE TABLE project_plan_version (
    project_id TEXT NOT NULL REFERENCES project_record(project_id),
    version INTEGER NOT NULL CHECK (version > 0),
    spec_sha256 TEXT NOT NULL CHECK (spec_sha256 ~ '^[0-9a-f]{64}$'),
    sha256 TEXT NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    canonical_json TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (project_id,version)
);

CREATE TABLE project_command (
    command_id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL REFERENCES project_record(project_id),
    kind TEXT NOT NULL,
    expected_version BIGINT NOT NULL CHECK (expected_version > 0),
    input_sha256 TEXT NOT NULL CHECK (input_sha256 ~ '^[0-9a-f]{64}$'),
    payload_json JSONB NOT NULL CHECK (jsonb_typeof(payload_json) = 'object'),
    accepted_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    delivered_at TIMESTAMPTZ,
    outcome_json JSONB,
    lease_owner TEXT,
    lease_until TIMESTAMPTZ,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    CHECK ((lease_owner IS NULL) = (lease_until IS NULL))
);
CREATE INDEX project_command_ready ON project_command(next_attempt_at,accepted_at)
    WHERE delivered_at IS NULL;

CREATE TABLE project_review_invocation (
    invocation_id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL REFERENCES project_record(project_id),
    gate TEXT NOT NULL CHECK (gate IN ('SPEC','PLAN','STEP')),
    plan_version INTEGER,
    step_id TEXT,
    developer_attempt INTEGER CHECK (developer_attempt IS NULL OR developer_attempt > 0),
    retry INTEGER NOT NULL CHECK (retry BETWEEN 0 AND 1),
    input_sha256 TEXT NOT NULL CHECK (input_sha256 ~ '^[0-9a-f]{64}$'),
    request_blob_id TEXT NOT NULL REFERENCES artifact_blob(sha256),
    response_blob_id TEXT REFERENCES artifact_blob(sha256),
    profile_revision TEXT NOT NULL REFERENCES model_profile_revision(id),
    cost_micros BIGINT CHECK (cost_micros IS NULL OR cost_micros >= 0),
    status TEXT NOT NULL CHECK (status IN ('IN_FLIGHT','RECORDED','UNKNOWN')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ended_at TIMESTAMPTZ,
    CHECK ((gate = 'STEP' AND plan_version IS NOT NULL AND step_id IS NOT NULL AND developer_attempt IS NOT NULL)
        OR (gate <> 'STEP' AND step_id IS NULL AND developer_attempt IS NULL))
);
CREATE UNIQUE INDEX project_review_gate_retry ON project_review_invocation
    (project_id,gate,coalesce(plan_version,0),coalesce(step_id,''),coalesce(developer_attempt,0),retry);

CREATE TABLE project_review_verdict (
    invocation_id TEXT PRIMARY KEY REFERENCES project_review_invocation(invocation_id),
    project_id TEXT NOT NULL REFERENCES project_record(project_id),
    decision TEXT NOT NULL CHECK (decision IN ('APPROVE','REVISE')),
    input_sha256 TEXT NOT NULL CHECK (input_sha256 ~ '^[0-9a-f]{64}$'),
    verdict_json JSONB NOT NULL CHECK (jsonb_typeof(verdict_json) = 'object'),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE project_step_attempt (
    project_id TEXT NOT NULL REFERENCES project_record(project_id),
    plan_version INTEGER NOT NULL,
    step_id TEXT NOT NULL,
    attempt INTEGER NOT NULL CHECK (attempt > 0),
    input_sha256 TEXT NOT NULL CHECK (input_sha256 ~ '^[0-9a-f]{64}$'),
    seed_sha256 TEXT NOT NULL REFERENCES workspace_snapshot(sha256),
    candidate_sha256 TEXT REFERENCES workspace_snapshot(sha256),
    run_id TEXT UNIQUE REFERENCES run_request(run_id),
    status TEXT NOT NULL,
    check_invocation_id TEXT,
    diff_blob_id TEXT REFERENCES artifact_blob(sha256),
    review_invocation_id TEXT UNIQUE REFERENCES project_review_invocation(invocation_id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (project_id,plan_version,step_id,attempt),
    FOREIGN KEY (project_id,plan_version) REFERENCES project_plan_version(project_id,version)
);

CREATE TABLE project_event (
    project_id TEXT NOT NULL REFERENCES project_record(project_id),
    sequence BIGINT NOT NULL CHECK (sequence > 0),
    event_id TEXT NOT NULL UNIQUE,
    type TEXT NOT NULL,
    payload_json JSONB NOT NULL CHECK (jsonb_typeof(payload_json) = 'object'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (project_id,sequence)
);

CREATE TABLE project_projection (
    project_id TEXT PRIMARY KEY REFERENCES project_record(project_id),
    status TEXT NOT NULL,
    last_sequence BIGINT NOT NULL DEFAULT 0 CHECK (last_sequence >= 0),
    current_step_id TEXT,
    current_attempt INTEGER,
    needs_operator_reason TEXT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
