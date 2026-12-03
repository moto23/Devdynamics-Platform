ALTER TABLE tracked_repositories
    ADD COLUMN history_start timestamptz,
    ADD COLUMN lookback_days integer NOT NULL DEFAULT 30 CHECK (lookback_days BETWEEN 1 AND 3650),
    ADD COLUMN request_budget integer NOT NULL DEFAULT 24 CHECK (request_budget BETWEEN 3 AND 100),
    ADD COLUMN page_budget integer NOT NULL DEFAULT 20 CHECK (page_budget BETWEEN 1 AND 100),
    ADD COLUMN record_budget integer NOT NULL DEFAULT 1000 CHECK (record_budget BETWEEN 1 AND 10000),
    ADD COLUMN execution_seconds integer NOT NULL DEFAULT 300 CHECK (execution_seconds BETWEEN 30 AND 1800),
    ADD COLUMN publication_approved boolean NOT NULL DEFAULT false,
    ADD COLUMN publication_epoch bigint NOT NULL DEFAULT 0,
    ADD COLUMN public_verified_at timestamptz,
    ADD COLUMN public_retry_at timestamptz,
    ADD COLUMN public_rate_limited_until timestamptz;

ALTER TABLE sync_runs
    ADD COLUMN backfill boolean NOT NULL DEFAULT false,
    ADD COLUMN history_start timestamptz,
    ADD COLUMN lookback_days integer NOT NULL DEFAULT 30,
    ADD COLUMN request_budget integer NOT NULL DEFAULT 24,
    ADD COLUMN page_budget integer NOT NULL DEFAULT 20,
    ADD COLUMN record_budget integer NOT NULL DEFAULT 1000,
    ADD COLUMN execution_seconds integer NOT NULL DEFAULT 300,
    ADD COLUMN slice_started_at timestamptz,
    ADD COLUMN slice_requests integer NOT NULL DEFAULT 0,
    ADD COLUMN slice_pages integer NOT NULL DEFAULT 0,
    ADD COLUMN slice_records integer NOT NULL DEFAULT 0,
    ADD COLUMN requests_attempted bigint NOT NULL DEFAULT 0,
    ADD COLUMN pages_committed bigint NOT NULL DEFAULT 0,
    ADD COLUMN records_received bigint NOT NULL DEFAULT 0,
    ADD COLUMN retries bigint NOT NULL DEFAULT 0,
    ADD COLUMN failures bigint NOT NULL DEFAULT 0,
    ADD COLUMN commits_inserted bigint NOT NULL DEFAULT 0,
    ADD COLUMN pulls_inserted bigint NOT NULL DEFAULT 0,
    ADD COLUMN commits_updated bigint NOT NULL DEFAULT 0,
    ADD COLUMN pulls_updated bigint NOT NULL DEFAULT 0,
    ADD COLUMN publication_epoch bigint,
    ADD COLUMN commits_window_start timestamptz,
    ADD COLUMN pulls_window_start timestamptz,
    ADD COLUMN commits_completed_at timestamptz,
    ADD COLUMN pulls_completed_at timestamptz;

ALTER TABLE commits ADD COLUMN publication_epoch bigint;
ALTER TABLE pull_requests ADD COLUMN publication_epoch bigint;

-- Clear previously collected commit email from operational GitHub rows.
UPDATE commits c SET author_email = NULL
FROM tracked_repositories r
WHERE r.id = c.repository_id AND r.provider = 'github' AND c.author_email IS NOT NULL;

CREATE VIEW public_github_repositories AS
SELECT id, full_name, publication_epoch, public_verified_at
FROM tracked_repositories
WHERE provider = 'github' AND active AND publication_approved
  AND NOT private_repository AND external_id IS NOT NULL
  AND public_verified_at >= now() - interval '30 minutes';
