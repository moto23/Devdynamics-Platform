CREATE TABLE publication_observation (
    id integer PRIMARY KEY CHECK (id = 1),
    outcome varchar(12) NOT NULL CHECK (outcome IN ('PUBLISHED', 'FAILED', 'WITHDRAWN')),
    recorded_at timestamptz NOT NULL,
    expires_at timestamptz,
    CHECK ((outcome = 'PUBLISHED') = (expires_at IS NOT NULL))
);
