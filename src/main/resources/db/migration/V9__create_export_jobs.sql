CREATE TABLE export_jobs (
 job_id UUID PRIMARY KEY, job_json JSONB NOT NULL,
 status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING','PROCESSING','COMPLETED','FAILED')),
 attempt_count INTEGER NOT NULL CHECK (attempt_count >= 0),
 max_attempts INTEGER NOT NULL CHECK (max_attempts > 0),
 lease_expires_at TIMESTAMPTZ, created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
 CHECK (attempt_count <= max_attempts),
 CHECK ((status = 'PROCESSING') = (lease_expires_at IS NOT NULL))
);
CREATE INDEX export_jobs_recovery ON export_jobs(status,lease_expires_at,created_at);
CREATE TABLE export_snapshots (
 snapshot_id UUID PRIMARY KEY, diagram_id UUID NOT NULL, diagram_version INTEGER NOT NULL,
 title TEXT NOT NULL, data JSONB NOT NULL, captured_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE export_outbox (
 job_id UUID PRIMARY KEY REFERENCES export_jobs(job_id) ON DELETE CASCADE,
 dispatch_token UUID, locked_until TIMESTAMPTZ, published_at TIMESTAMPTZ,
 created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX export_outbox_pending ON export_outbox(published_at,locked_until,created_at);
