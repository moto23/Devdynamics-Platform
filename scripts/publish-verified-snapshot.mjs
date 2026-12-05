// One operator invocation updates the existing aggregate pointer. No timer or deployment.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { createRequire } from 'node:module';
import { MAX_SNAPSHOT_BYTES, matchesManifest, validManifest, validSnapshot } from '../frontend/src/snapshot-contract.ts';

const api = 'https://devdynamics-platform.onrender.com';
const viewer = 'https://devdynamics-v2-static-preview.vercel.app';
const names = ['angular/angular', 'grafana/grafana', 'micrometer-metrics/micrometer', 'prometheus/prometheus',
  'spring-projects/spring-boot', 'spring-projects/spring-framework'];
const digest = text => createHash('sha256').update(text).digest('hex');
const maxBundle = 768 * 1024;

async function read(stream, maximum) {
  const parts = [];
  let bytes = 0;
  for await (const part of stream) {
    bytes += part.length;
    assert.ok(bytes <= maximum, 'Publication response exceeded its byte limit.');
    parts.push(part);
  }
  return Buffer.concat(parts).toString('utf8');
}
async function publicGet(url, maximum) {
  const response = await fetch(url, {redirect:'error', credentials:'omit', cache:'no-store', signal:AbortSignal.timeout(12000)});
  assert.equal(response.status, 200, 'Public source unavailable.');
  return read(response.body, maximum);
}
let stage = 'validation';
async function publish() {
  assert.ok(['--check','--verify','--publish'].includes(process.argv[2]), 'Specify --check, --verify or --publish.');
  assert.ok(process.env.VERCEL_OIDC_TOKEN && /^store_[a-z0-9]+$/i.test(process.env.BLOB_STORE_ID ?? ''), 'Project-bound Blob OIDC required.');
  assert.ok(!process.env.BLOB_READ_WRITE_TOKEN, 'Use the scoped project OIDC session.');
  const {get,head,put} = createRequire(import.meta.url)('@vercel/blob');
  const config = JSON.parse(await publicGet(viewer + '/delivery/config.json', 2048));
  assert.equal(config.publicApiOrigin, api);
  const pointer = new URL(config.publicationUrl);
  const expectedOrigin = 'https://' + process.env.BLOB_STORE_ID.slice(6).toLowerCase() + '.public.blob.vercel-storage.com';
  assert.equal(pointer.href, expectedOrigin + '/devdynamics-preview/current.json');
  const options = {access:'public', storeId:process.env.BLOB_STORE_ID, oidcToken:process.env.VERCEL_OIDC_TOKEN};
  const metadata = await head(pointer.href, {...options,abortSignal:AbortSignal.timeout(15000)});
  assert.equal(metadata.url,pointer.href);
  assert.ok(metadata.etag && !metadata.etag.startsWith('W/'), 'Storage must supply a strong ETag.');
  const previous = await get(pointer.href, {...options,useCache:false,abortSignal:AbortSignal.timeout(15000)});
  assert.equal(previous?.statusCode, 200, 'Existing publication pointer required.');
  assert.equal(previous.blob.etag?.replace(/^W\//,''), metadata.etag, 'Pointer changed during validation.');
  const old = JSON.parse(await read(previous.stream, maxBundle));
  assert.equal(old.manifest?.state, 'published', 'A withdrawn pointer requires a separate release decision.');
  const oldTime = Date.parse(old.manifest.generatedAt);
  assert.ok(validManifest(old.manifest, oldTime) && validSnapshot(JSON.parse(old.payload), oldTime) &&
    matchesManifest(old.manifest, JSON.parse(old.payload), digest(old.payload)), 'Existing pointer failed integrity verification.');

  if (process.argv[2] === '--verify') {
    assert.ok(validManifest(old.manifest) && validSnapshot(JSON.parse(old.payload)), 'Published data expired.');
    const stored = JSON.parse(old.payload);
    assert.deepEqual(stored.repositories.map(r=>r.fullName).sort(), names);
    console.log(JSON.stringify({operation:'--verify',repositories:names.length,generatedAt:stored.generatedAt,
      expiresAt:stored.expiresAt,bytes:metadata.size,sha256:old.manifest.sha256}));
    return;
  }
  const text = await publicGet(api + '/api/public/snapshot', MAX_SNAPSHOT_BYTES);
  const data = JSON.parse(text);
  assert.ok(validSnapshot(data), 'Source snapshot is invalid or expired.');
  assert.deepEqual(data.repositories.map(r=>r.fullName).sort(), names, 'All six approved repositories must have completed a sync.');
  const coverage = JSON.parse(await publicGet(api + '/api/public/analytics/coverage?limit=12', 24*1024));
  assert.deepEqual(coverage.map(r=>r.fullName).sort(), names, 'Public eligibility changed.');
  const deadline = Date.parse(data.expiresAt);
  assert.ok(coverage.every(r=>Date.parse(r.publicationExpiresAt)>=deadline), 'Visibility deadline changed.');
  assert.ok(Date.parse(data.generatedAt)>oldTime && deadline>Date.now()+90000, 'Insufficient verified lifetime.');
  const manifest = {schemaVersion:1, state:'published', id:data.id, generatedAt:data.generatedAt, expiresAt:data.expiresAt, sha256:digest(text)};
  const bundle = JSON.stringify({manifest,payload:text});
  assert.ok(Buffer.byteLength(bundle)<=maxBundle && validManifest(manifest) && matchesManifest(manifest,data,digest(text)));
  if(process.argv[2]==='--publish'){
    stage = 'conditional overwrite';
    const result = await put(previous.blob.pathname,bundle,{...options,allowOverwrite:true,addRandomSuffix:false,
      ifMatch:metadata.etag,contentType:'application/json',cacheControlMaxAge:60,abortSignal:AbortSignal.timeout(15000)});
    assert.equal(result.url,pointer.href);
    stage = 'readback';
    // Provider cache invalidation can briefly return the previous object after a successful write.
    for (const delay of [0, 3000, 10000, 20000, 30000]) {
      if (delay) await new Promise(resolve => setTimeout(resolve, delay));
      const saved = await get(pointer.href, {...options,useCache:false,abortSignal:AbortSignal.timeout(15000)});
      assert.equal(saved?.statusCode,200);
      const bytes = await read(saved.stream,maxBundle);
      if (digest(bytes) === digest(bundle)) break;
      assert.equal(saved.blob.etag?.replace(/^W\//,''),metadata.etag,'Publication changed after overwrite.');
      assert.ok(delay !== 30000, 'Publication readback deadline reached.');
    }
  }
  console.log(JSON.stringify({operation:process.argv[2],repositories:names.length,bytes:Buffer.byteLength(bundle),expiresAt:data.expiresAt}));
}
publish().catch(error=>{
  // Never include provider responses, request headers, payloads or credentials in logs.
  const kind = /^[A-Za-z]{1,60}Error$/.test(error.constructor?.name) ? error.constructor.name : 'ProviderError';
  const category = ['access denied','permission','unauthorized','forbidden','precondition','etag','content type',
    'cache-control','oidc','not found','token','network','fetch failed','not supported'].find(key =>
      String(error.message).toLowerCase().includes(key));
  console.error(error.code==='ERR_ASSERTION' ? String(error.message).split('\n')[0] :
    `Publication failed at ${stage} (${kind}, ${category ?? 'unclassified'}).`);
  process.exitCode=1;
});
