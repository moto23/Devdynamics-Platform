CREATE TABLE operator_audit_events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    actor varchar(12) NOT NULL,
    action varchar(32) NOT NULL,
    outcome varchar(12) NOT NULL,
    repository_id bigint
);

CREATE INDEX idx_operator_audit_recent ON operator_audit_events (occurred_at DESC, id DESC);

-- Adopt existing shorter schedules at the new minimum.
UPDATE tracked_repositories SET sync_interval_minutes = greatest(5, least(10080, sync_interval_minutes))
WHERE sync_interval_minutes NOT BETWEEN 5 AND 10080;

ALTER TABLE tracked_repositories ADD CONSTRAINT ck_bounded_sync_interval
    CHECK (sync_interval_minutes BETWEEN 5 AND 10080);

CREATE TABLE github_request_cooldown (
    id integer PRIMARY KEY CHECK (id = 1),
    retry_at timestamptz NOT NULL
);
