import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { existsSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { extname, resolve, sep } from 'node:path';
import puppeteer from 'puppeteer-core';
import { fixture } from './snapshot-contract.test.mjs';

const chrome = [process.env.CHROME_PATH, '/usr/bin/google-chrome', '/usr/bin/chromium',
  'C:/Program Files/Google/Chrome/Application/chrome.exe'].find(path => path && existsSync(path));
assert.ok(chrome, 'A supported Chrome executable is required.');
const directory = resolve('dist/static/browser');
const prior = fixture();
const bytes = JSON.stringify(prior);
const sha256 = createHash('sha256').update(bytes).digest('hex');
const manifest = { schemaVersion: 1, state: 'published', id: prior.id, generatedAt: prior.generatedAt,
  expiresAt: prior.expiresAt, sha256 };
let state = 'unavailable', publication = manifest, attempts = 0;
const api = createServer((request, response) => {
  attempts++;
  response.setHeader('Access-Control-Allow-Origin', origin);
  if (state === 'slow') {
    const timer = setTimeout(() => response.writeHead(503).end(), 8000);
    response.once('close', () => clearTimeout(timer));
    return;
  }
  if (state === 'unavailable') return response.writeHead(503).end();
  const next = fixture(Date.now(), 8);
  next.generatedAt = new Date().toISOString();
  if (state === 'removed') next.repositories = [];
  response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(next));
});
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css',
  '.woff2': 'font/woff2', '.svg': 'image/svg+xml' };
const statics = createServer(async (request, response) => {
  const path = new URL(request.url, origin).pathname;
  if (path === '/delivery/config.json') {
    return response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({
      publicApiOrigin: apiOrigin, operatorOrigin: apiOrigin }));
  }
  if (path === '/delivery/manifest.json') {
    return response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(publication));
  }
  if (path === '/delivery/snapshot-' + prior.id + '.json') {
    return response.writeHead(200, { 'Content-Type': 'application/json' }).end(bytes);
  }
  const file = extname(path) ? resolve(directory, '.' + path) : resolve(directory, 'index.html');
  if (!file.startsWith(directory + sep)) return response.writeHead(404).end();
  try {
    const content = await readFile(file);
    response.writeHead(200, { 'Content-Type': mime[extname(file)] ?? 'application/octet-stream' }).end(content);
  } catch { response.writeHead(404).end(); }
});
async function listen(server) {
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  return 'http://127.0.0.1:' + server.address().port;
}
const origin = await listen(statics);
const apiOrigin = await listen(api);
const browser = await puppeteer.launch({ executablePath: chrome, headless: true, args: ['--no-sandbox'] });
try {
  const page = await browser.newPage();
  const waitText = (selector, phrase, timeout = 15_000) => page.waitForFunction(
    (element, text) => document.querySelector(element)?.textContent?.includes(text), { timeout }, selector, phrase);
  await page.setViewport({ width: 390, height: 844 });
  await page.goto(origin + '/repositories/fixture~repo', { waitUntil: 'domcontentloaded' });
  await waitText('h1', 'Repository detail');
  const shellMs = await page.evaluate(() => Math.round(performance.now()));
  await waitText('[data-activity]', '6 commits');
  const snapshotMs = await page.evaluate(() => Math.round(performance.now()));
  await waitText('[data-freshness]', 'Published snapshot');
  console.log('STATIC loopback mobile shellMs=%d snapshotMs=%d', shellMs, snapshotMs);
  const ready = () => page.waitForFunction(() => Array.from(document.querySelectorAll('button')).some(
    button => !button.disabled && button.textContent?.includes('Refresh live data')));
  await ready();
  assert.equal(attempts, 3);
  const recheck = () => page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  publication = { ...manifest, sha256: 'f'.repeat(64) };
  await recheck();
  await waitText('[data-freshness]', 'No eligible data');
  assert.equal(await page.$('[data-activity]'), null);
  publication = manifest;
  await recheck();
  await waitText('[data-activity]', '6 commits');

  state = 'slow';
  await page.reload({ waitUntil: 'domcontentloaded' });
  await waitText('[data-activity]', '6 commits');
  await ready();
  assert.equal(attempts, 6);
  state = 'live';
  await page.evaluate(() => Array.from(document.querySelectorAll('button')).find(
    button => button.textContent?.includes('Refresh live data')).click());
  await waitText('[data-activity]', '8 commits');
  await waitText('[data-freshness]', 'Live API response');
  await ready();
  state = 'removed';
  await page.evaluate(() => Array.from(document.querySelectorAll('button')).find(
    button => button.textContent?.includes('Refresh live data')).click());
  await waitText('[data-freshness]', 'No eligible data');
  assert.equal(await page.$('[data-activity]'), null);
  state = 'unavailable';
  publication = { schemaVersion: 1, state: 'withdrawn' };
  await page.reload({ waitUntil: 'domcontentloaded' });
  await waitText('h1', 'Repository detail');
  await waitText('[data-freshness]', 'No eligible data');
  assert.equal(await page.$('[data-activity]'), null);
  await waitText('[data-freshness]', 'withdrawn');
  publication = {...manifest, generatedAt: new Date(Date.now() - 120_000).toISOString(),
    expiresAt: new Date(Date.now() - 60_000).toISOString()};
  await recheck();
  await waitText('[data-freshness]', 'expired');
  assert.equal(await page.$('[data-activity]'), null);

} finally {
  await browser.close();
  statics.closeAllConnections(); statics.close();
  api.closeAllConnections(); api.close();
}
