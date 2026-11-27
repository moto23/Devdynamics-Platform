ALTER TABLE sync_runs
    ADD COLUMN phase varchar(20) NOT NULL DEFAULT 'METADATA',
    ADD COLUMN next_url text,
    ADD COLUMN window_end timestamptz,
    ADD COLUMN retry_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ADD COLUMN rate_limited_until timestamptz,
    ADD COLUMN attempts integer NOT NULL DEFAULT 0;

CREATE UNIQUE INDEX uq_sync_runs_unfinished_repository
    ON sync_runs (repository_id) WHERE completed_at IS NULL;
CREATE INDEX idx_sync_runs_ready
    ON sync_runs (retry_at, id) WHERE completed_at IS NULL;
CREATE INDEX idx_sync_runs_rate_limit
    ON sync_runs (rate_limited_until) WHERE rate_limited_until IS NOT NULL;
