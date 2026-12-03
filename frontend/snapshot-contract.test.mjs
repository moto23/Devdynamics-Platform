import assert from 'node:assert/strict';
import { test } from 'node:test';
import { matchesManifest, validManifest, validSnapshot } from './src/snapshot-contract.ts';

export function fixture(now = Date.now(), first = 6) {
  const date = new Date(now).toISOString().slice(0, 10);
  return { schemaVersion: 1, id: '11111111-1111-4111-8111-111111111111', source: 'GitHub',
    generatedAt: new Date(now - 1000).toISOString(), expiresAt: new Date(now + 120_000).toISOString(),
    coverageStart: date, repositories: [{ fullName: 'fixture/repo', url: 'https://github.com/fixture/repo',
      lastSuccessfulSyncAt: new Date(now - 2000).toISOString(),
      totals: { commits: first, pullRequests: 3, openPullRequests: 1, contributors: 2, commitContributors: 1,
        pullContributors: 2, mergedPullRequests: 1, firstCommit: null, lastCommit: null, firstPull: null, lastPull: null,
        averageCycleHours: 3, medianCycleHours: 3, p95CycleHours: 3 },
      days: [{ date, commits: first, opened: 3, merged: 1 }] }] };
}

test('rejects expiry, malformed values, injected personal fields, and invalid source links', () => {
  const now = Date.now(), copy = fixture(now);
  assert.ok(validSnapshot(copy, now));
  assert.ok(!validSnapshot(copy, now + 121_000));
  assert.ok(!validSnapshot({ ...copy, expiresAt: new Date(now + 31 * 60_000).toISOString() }, now));
  copy.repositories[0].totals.email = 'fixture@example.test';
  assert.ok(!validSnapshot(copy, now));
  delete copy.repositories[0].totals.email;
  copy.repositories[0].url = 'https://example.test/';
  assert.ok(!validSnapshot(copy, now));
});

test('validates manifest states, binding and expiration', () => {
  const now = Date.now(), snapshot = fixture(now);
  const { id, generatedAt, expiresAt } = snapshot;
  const sha256 = 'a'.repeat(64);
  const manifest = { schemaVersion: 1, state: 'published', id, generatedAt, expiresAt, sha256 };
  assert.ok(validManifest(manifest, now) && matchesManifest(manifest, snapshot, sha256));
  assert.ok(!matchesManifest(manifest, snapshot, 'b'.repeat(64)));
  assert.ok(!validManifest(manifest, now + 121_000));
  assert.ok(validManifest({ schemaVersion: 1, state: 'withdrawn' }, now));
  assert.ok(!validManifest({ schemaVersion: 1, state: 'withdrawn', id }, now));
});
