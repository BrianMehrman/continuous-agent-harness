-- An in-flight reviewer call becomes an uncertain, charged outcome after its deadline.
ALTER TABLE project_review_invocation
    ADD COLUMN lease_until TIMESTAMPTZ;

-- Earlier local test invocations predate the lease column. Preserve their receipts.
UPDATE project_review_invocation
SET status='UNKNOWN',ended_at=coalesce(ended_at,now())
WHERE status='IN_FLIGHT';
UPDATE project_review_invocation
SET ended_at=coalesce(ended_at,created_at)
WHERE status<>'IN_FLIGHT';

ALTER TABLE project_review_invocation
    ADD CONSTRAINT project_review_lease_state CHECK
        ((status = 'IN_FLIGHT' AND lease_until IS NOT NULL AND ended_at IS NULL)
        OR (status <> 'IN_FLIGHT' AND lease_until IS NULL AND ended_at IS NOT NULL));
