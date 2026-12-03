import assert from 'node:assert/strict';
import { test } from 'node:test';
import { matchesManifest, validManifest, validSnapshot } from './src/snapshot-contract.ts';

import { fixture } from './snapshot-fixture.mjs';
export { fixture };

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
