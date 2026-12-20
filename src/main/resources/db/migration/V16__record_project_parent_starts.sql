-- A frozen Project is retried until its stable Temporal parent start is acknowledged.
CREATE TABLE project_parent_start (
    project_id TEXT PRIMARY KEY REFERENCES project_record(project_id),
    started_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
