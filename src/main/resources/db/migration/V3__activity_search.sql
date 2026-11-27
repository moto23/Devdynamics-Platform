CREATE TABLE activity_search_state (
    id smallint PRIMARY KEY CHECK (id = 1),
    source_id uuid NOT NULL DEFAULT gen_random_uuid(),
    revision bigint NOT NULL DEFAULT 0
);

INSERT INTO activity_search_state (id) VALUES (1);

CREATE INDEX idx_commits_keyword_search ON commits
    USING gin (to_tsvector('simple', message || ' ' || sha));

CREATE INDEX idx_pull_requests_keyword_search ON pull_requests
    USING gin (to_tsvector('simple', title || ' ' || number::text));
