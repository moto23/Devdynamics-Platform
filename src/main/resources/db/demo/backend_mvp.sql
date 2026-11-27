-- Explicit synthetic fixture. Rows use the demo provider and are excluded from normal analytics.
INSERT INTO tracked_repositories (provider, full_name, nickname, description)
VALUES ('demo', 'demo/backend-mvp', '[DEMO] Backend MVP', 'Synthetic fixture for local verification.')
ON CONFLICT (provider, full_name) DO NOTHING;

INSERT INTO contributors (provider, external_id, login, name, bot)
VALUES ('demo', 'alice', 'demo-alice', 'Demo Alice', false),
       ('demo', 'bot', 'demo-bot', 'Demo Automation', true)
ON CONFLICT (provider, external_id) DO NOTHING;

INSERT INTO commits (repository_id, contributor_id, sha, author_name, message, committed_at)
SELECT r.id, c.id, v.sha, c.name, v.message, v.committed_at::timestamptz
FROM (VALUES
    ('alice', 'demo-01', '[DEMO] Add a fixture', '2026-01-05T10:00:00Z'),
    ('alice', 'demo-02', '[DEMO] Review fixture', '2026-01-06T10:00:00Z'),
    ('bot', 'demo-03', '[DEMO] Refresh fixture', '2026-01-06T10:00:00Z')
) AS v(author, sha, message, committed_at)
JOIN contributors c ON c.provider = 'demo' AND c.external_id = v.author
CROSS JOIN tracked_repositories r
WHERE r.provider = 'demo' AND r.full_name = 'demo/backend-mvp'
ON CONFLICT (repository_id, sha) DO NOTHING;

INSERT INTO pull_requests (repository_id, contributor_id, external_id, number, title, state, author_login,
                           created_at, updated_at, merged_at, closed_at)
SELECT r.id, c.id, v.external_id, v.number, v.title, v.state, c.login,
       v.created_at::timestamptz, v.updated_at::timestamptz, v.merged_at::timestamptz, v.merged_at::timestamptz
FROM (VALUES
    ('demo-pr-1', 1, '[DEMO] Merge fixture', 'closed',
     '2026-01-05T10:00:00Z', '2026-01-05T16:00:00Z', '2026-01-05T16:00:00Z'),
    ('demo-pr-2', 2, '[DEMO] Open fixture', 'open',
     '2026-01-06T10:00:00Z', '2026-01-06T10:00:00Z', NULL)
) AS v(external_id, number, title, state, created_at, updated_at, merged_at)
CROSS JOIN contributors c
CROSS JOIN tracked_repositories r
WHERE r.provider = 'demo' AND r.full_name = 'demo/backend-mvp' AND c.provider = 'demo' AND c.external_id = 'alice'
ON CONFLICT (repository_id, number) DO NOTHING;
