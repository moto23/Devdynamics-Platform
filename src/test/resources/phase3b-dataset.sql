INSERT INTO tracked_repositories (id, full_name, external_id, publication_approved, public_verified_at, publication_epoch)
SELECT i, 'benchmark/repo-' || i, i::text, true, now(), 1 FROM generate_series(1, 6) i;

INSERT INTO contributors (id, provider, external_id, login, bot)
SELECT i, 'github', i::text, 'bench-' || i, i % 31 = 0 FROM generate_series(1, 300) i;

INSERT INTO commits (repository_id, contributor_id, sha, author_name, message, committed_at, publication_epoch)
SELECT 1 + i % 6, 1 + (i / 7) % 300, md5(i::text), 'Benchmark fixture',
       CASE WHEN i % 77 = 0 THEN 'scheduler reconcile' ELSE 'update component' END,
       timestamptz '2026-01-01 00:00Z' + (i / 3) * interval '5 minutes', 1
FROM generate_series(1, 24000) i;

INSERT INTO pull_requests (repository_id, contributor_id, external_id, number, title, state, created_at, updated_at, merged_at, publication_epoch)
SELECT 1 + i % 6, 1 + (i / 7) % 300, i::text, i,
       CASE WHEN i % 97 = 0 THEN 'scheduler reconcile' ELSE 'update component' END,
       CASE WHEN i % 7 = 0 THEN 'open' ELSE 'closed' END,
       stamp, stamp + interval '2 days', CASE WHEN i % 7 > 1 THEN stamp + interval '1 day' END, 1
FROM generate_series(1, 12000) i
CROSS JOIN LATERAL (SELECT timestamptz '2026-01-01 00:00Z' + (i / 3) * interval '10 minutes' AS stamp) t;

ANALYZE;
