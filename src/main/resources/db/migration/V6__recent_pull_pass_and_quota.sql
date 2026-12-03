ALTER TABLE sync_runs
    ADD COLUMN recent_worker uuid,
    ADD COLUMN provisional_observed_at timestamptz,
    ADD COLUMN last_attempt_at timestamptz;

CREATE TABLE github_core_budget (
    credential_scope varchar(16) PRIMARY KEY,
    remaining integer NOT NULL CHECK (remaining >= 0),
    reset_at timestamptz NOT NULL
);
