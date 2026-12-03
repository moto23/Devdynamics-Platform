import assert from 'node:assert/strict';
import { mkdir } from 'node:fs/promises';
import { resolve } from 'node:path';
import puppeteer from 'puppeteer-core';

const root = new URL(process.argv[2] ?? 'http://127.0.0.1:4200');
const output = resolve(process.argv[3] ?? '../target/stage4-screenshots');
const browser = await puppeteer.launch({
  executablePath: process.env.CHROME_PATH ?? 'C:/Program Files/Google/Chrome/Application/chrome.exe',
  headless: true,
});
const errors = [];
const page = await browser.newPage();
page.on('pageerror', error => errors.push(error.message));
page.on('request', request => {
  if (request.headers()['x-admin-key']) errors.push('Admin key sent by browser');
});
const at = path => new URL(path, root).href;
const text = selector => page.$eval(selector, element => element.textContent.trim());
const visit = async (path, selector) => {
  await page.goto(at(path), { waitUntil: 'networkidle0' });
  await page.waitForSelector(selector);
};
const loaded = async selector => {
  await page.waitForSelector(selector);
  await page.waitForSelector('.loading', { hidden: true });
};
const update = async (selector, urlPart) => {
  await page.click(selector);
  await page.waitForFunction(part => location.search.includes(part), {}, urlPart);
  await page.waitForSelector('.loading', { hidden: true });
};

try {
  await mkdir(output, { recursive: true });
  for (const [width, height] of [[1440, 1000], [768, 1024], [390, 844]]) {
    await page.setViewport({ width, height, deviceScaleFactor: 1 });
    await visit('/dashboard', 'dd-timeline svg');
    await page.evaluate(() => document.fonts.ready.then(() => undefined));
    assert.equal(await text('h1'), 'Engineering overview');
    assert.ok(await page.$('dd-heatmap button[aria-label]'));
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
      `Unintended horizontal overflow at ${width}px`);
    if (width < 960) {
      await page.click('button[aria-controls="primary-navigation"]');
      assert.equal(await page.$eval('button[aria-controls="primary-navigation"]', el => el.getAttribute('aria-expanded')), 'true');
      await page.click('button[aria-controls="primary-navigation"]');
    }
    assert.equal(await text('nav a[aria-current="page"]'), 'Overview');
    await page.screenshot({ path: resolve(output, `overview-${width}.png`), fullPage: true });
  }
  await page.setViewport({ width: 1440, height: 1000, deviceScaleFactor: 1 });
  await visit('/dashboard', 'dd-timeline svg');
  await page.keyboard.press('Tab');
  assert.equal(await page.evaluate(() => document.activeElement.textContent.trim()), 'Skip to content');
  await page.click('nav a[href="/repositories"]');
  await loaded('table tbody a[href^="/repositories/"]');
  await page.click('table tbody a[href^="/repositories/"]');
  await loaded('.segmented');
  await update('.segmented button:last-child', 'tab=pulls');
  assert.match(await text('.table-panel h2'), /Pull request activity/);

  await visit('/commits', 'dd-heatmap button');
  await update('dd-heatmap button', 'from=');
  assert.ok(await page.$('table tbody tr'));
  await visit('/pulls', '.status-breakdown');
  await page.select('select[name="state"]', 'merged');
  await update('form button[type="submit"]', 'state=merged');
  assert.match(await text('table tbody'), /Merged/);
  await visit('/contributors', 'table tbody tr');
  await page.select('select[name="sortBy"]', 'score');
  await update('form button[type="submit"]', 'sortBy=score');
  assert.ok(await page.$('table tbody tr'));

  await visit('/search', '.engine');
  assert.match(await text('.engine'), /PostgreSQL|Elasticsearch/);
  await update('nav.pagination button:last-child', 'page=1');
  assert.match(await text('nav.pagination'), /Page 2/);
  await page.type('input[name="q"]', 'fixture');
  await page.select('select[name="type"]', 'commit');
  await page.select('select[name="repository"]', 'demo/backend-mvp');
  await update('form button[type="submit"]', 'type=commit');
  assert.ok(await page.$('table tbody tr'));
  await page.screenshot({ path: resolve(output, 'search-1440.png'), fullPage: true });

  await visit('/system', '.service-list');
  assert.match(await text('.service-list'), /PostgreSQL\s*Available/);
  const caps = await (await fetch(at('/workspace.json'))).json();
  if (caps.operator) {
    await visit('/dashboard', 'select[name="workspace"]');
    await page.select('select[name="workspace"]', 'github');
    await page.waitForFunction(() => location.search.includes('workspace=github'));
    await page.waitForSelector('.stats');
    const validation = await page.evaluate(async () => {
      const result = await fetch('/api/v1/repositories', { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ fullName: 'invalid' }) });
      return result.status;
    });
    assert.equal(validation, 400);
    const privateDenied = await fetch(at('/api/v1/repositories'));
    assert.equal(privateDenied.status, 403);
    const crossOrigin = await fetch(at('/api/v1/repositories'), {
      method: 'POST', headers: { Origin: 'http://untrusted.invalid', 'Sec-Fetch-Site': 'cross-site' },
    });
    assert.equal(crossOrigin.status, 403);
  }
  assert.deepEqual(errors, []);
  console.log('Chrome passed overview, responsive widths, keyboard focus, repository detail, analytics filters, contributor sorting, search pagination, health and operator isolation.');
} finally {
  await browser.close();
}
