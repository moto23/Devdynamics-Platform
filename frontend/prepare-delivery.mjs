import { createHash, randomUUID } from 'node:crypto';
import { mkdir, readFile, rename, stat, writeFile, readdir, unlink } from 'node:fs/promises';
import { resolve, join } from 'node:path';
import { MAX_SNAPSHOT_BYTES, validSnapshot } from './src/snapshot-contract.ts';

const [operation, input] = process.argv.slice(2);
const target = resolve('dist/static/browser/delivery');
await mkdir(target, { recursive: true });

async function replace(name, content) {
  const temporary = join(target, '.incoming-' + randomUUID());
  try {
    await writeFile(temporary, content, { flag: 'wx' });
    await rename(temporary, join(target, name));
  } finally {
    await unlink(temporary).catch(error => { if (error.code !== 'ENOENT') throw error; });
  }
}

async function prune(keep) {
  for (const file of await readdir(target)) {
    if (file !== keep && /^snapshot-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.json$/.test(file)) {
      await unlink(join(target, file));
    }
  }
}

if (operation === '--configure') {
  const publicApiOrigin = process.env.DEVDYNAMICS_PUBLIC_API_ORIGIN ?? '';
  const operatorOrigin = process.env.DEVDYNAMICS_OPERATOR_ORIGIN ?? publicApiOrigin;
  const publicationUrl = process.env.DEVDYNAMICS_PUBLICATION_URL ?? '';
  for (const origin of [publicApiOrigin, operatorOrigin]) {
    if (origin && !/^https:\/\/[a-zA-Z0-9.-]+(?::[0-9]{1,5})?$/.test(origin)) {
      throw new Error('Static origin configuration requires exact HTTPS origins.');
    }
  }
  if (publicationUrl && !/^https:\/\/[a-z0-9.-]+(?::\d{1,5})?\/[a-z0-9/_-]+\.json$/.test(publicationUrl)) {
    throw new Error('Publication URL must be a public HTTPS JSON path without credentials or query parameters.');
  }
  await replace('config.json', JSON.stringify({ publicApiOrigin, operatorOrigin, publicationUrl }));
} else if (operation === '--snapshot' || operation === '--bundle') {
  if (!input || (await stat(input)).size > MAX_SNAPSHOT_BYTES) throw new Error('Snapshot is absent or oversized.');
  const bytes = await readFile(input);
  const body = JSON.parse(bytes);
  if (bytes.length > MAX_SNAPSHOT_BYTES || !validSnapshot(body) || !body.repositories.length) {
    throw new Error('Snapshot is expired, invalid or empty.');
  }
  const { id, generatedAt, expiresAt } = body;
  const manifest = { schemaVersion: 1, state: 'published', id, generatedAt,
    expiresAt, sha256: createHash('sha256').update(bytes).digest('hex') };
  if (operation === '--bundle') {
    const bundle = JSON.stringify({ manifest, payload: bytes.toString('utf8') });
    if (Buffer.byteLength(bundle) > 768 * 1024) throw new Error('Publication bundle is oversized.');
    await mkdir('../target', { recursive: true });
    await writeFile('../target/preview-publication.json', bundle);
  } else {
  const filename = 'snapshot-' + id + '.json';
  await replace(filename, bytes);
  await replace('manifest.json', JSON.stringify(manifest));
  await prune(filename);
  }
  console.log('Validated snapshot bytes=%d expiresAt=%s', bytes.length, expiresAt);
} else if (operation === '--withdraw') {
  await replace('manifest.json', JSON.stringify({ schemaVersion: 1, state: 'withdrawn' }));
  await prune();
} else if (operation === '--withdraw-bundle') {
  await mkdir('../target', { recursive: true });
  await writeFile('../target/preview-publication.json', JSON.stringify({
    manifest: { schemaVersion: 1, state: 'withdrawn' }, payload: null }));
} else {
  throw new Error('Use --configure, --snapshot <input>, --bundle <input>, --withdraw, or --withdraw-bundle.');
}
