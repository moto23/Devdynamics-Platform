-- Global keyset pages can read in sort order and stop at the page limit.
CREATE INDEX idx_commits_global_time ON commits (committed_at, id);
CREATE INDEX idx_pulls_global_updated ON pull_requests (updated_at, id);
