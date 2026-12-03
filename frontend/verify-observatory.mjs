import assert from 'node:assert/strict';
import { existsSync } from 'node:fs';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { extname, resolve, sep } from 'node:path';
import puppeteer from 'puppeteer-core';

const chrome = [process.env.CHROME_PATH, '/usr/bin/google-chrome', '/usr/bin/chromium',
  'C:/Program Files/Google/Chrome/Application/chrome.exe'].find(path => path && existsSync(path));
const artifacts = resolve('../target/phase4a-screenshots');
const baseline = resolve('../target/phase4a-baseline/frontend/dist/static/browser');
const current = resolve('dist/static/browser');
const numbers = {};
const errors = [];
await mkdir(artifacts, { recursive: true });
let root = current;
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.woff2': 'font/woff2' };
const server = createServer(async (req, res) => {
  const path = new URL(req.url, 'http://localhost').pathname;
  res.setHeader('Cache-Control', 'no-store');
  if (path.startsWith('/delivery/')) {
    const value = path.endsWith('/manifest.json') ? {schemaVersion: 1, state: 'withdrawn'} : {publicApiOrigin:'', operatorOrigin:''};
    return res.writeHead(200, {'Content-Type':'application/json'}).end(JSON.stringify(value));
  }
  if (path.startsWith('/api/')) return res.writeHead(503).end();
  const file = resolve(root, '.' + (extname(path) ? path : '/index.html'));
  if (!file.startsWith(root + sep)) return res.writeHead(404).end();
  try { const content = await readFile(file); res.writeHead(200, {'Content-Type': mime[extname(file)]}).end(content); }
  catch { res.writeHead(404).end(); }
});
await new Promise(done => server.listen(0, '127.0.0.1', done));
const origin = 'http://127.0.0.1:' + server.address().port;
let browser;
try {
  browser = await puppeteer.launch({executablePath: chrome, args:['--no-sandbox','--enable-unsafe-swiftshader']});
  async function sample(width, height, theme, options = {}) {
    const context = await browser.createBrowserContext();
    const page = await context.newPage();
    page.on('pageerror', e => errors.push(e.message));
    await page.setViewport({width,height,isMobile:width===390,hasTouch:width===390});
    await page.emulateMediaFeatures([{name:'prefers-color-scheme',value:theme},
      {name:'prefers-reduced-motion',value:options.reduce?'reduce':'no-preference'}]);
    await page.evaluateOnNewDocument(disableGL => {
      if (disableGL) {
        const get = HTMLCanvasElement.prototype.getContext;
        HTMLCanvasElement.prototype.getContext = function(type,...args) {
          return /^webgl/.test(type) ? null : get.call(this,type,...args);
        };
      }
      window.vitals = {lcp:0,cls:0};
      new PerformanceObserver(list => {window.vitals.lcp = list.getEntries().at(-1).startTime;})
        .observe({type:'largest-contentful-paint',buffered:true});
      new PerformanceObserver(list => {for (const entry of list.getEntries()) if (!entry.hadRecentInput) window.vitals.cls += entry.value;})
        .observe({type:'layout-shift',buffered:true});
    }, Boolean(options.disableGL));
    if (options.mobileProfile) {
      const client=await page.createCDPSession();
      await client.send('Network.enable');
      await client.send('Network.emulateNetworkConditions', {offline:false, latency:80,
        downloadThroughput:500_000, uploadThroughput:125_000});
      await client.send('Emulation.setCPUThrottlingRate', {rate:4});
    }
    await page.goto(origin, {waitUntil:'networkidle0'});
    await page.waitForSelector('h1');
    await page.evaluate(() => document.fonts.ready);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth),false);
    return {page,context};
  }
  for (const [label,dir] of [['before',baseline],['after',current]]) {
    if (!existsSync(dir)) continue;
    root = dir; console.log('Measuring',label);
    numbers[label] = [];
    for (let i=0;i<3;i++) {
      const {page,context}=await sample(390,844,'light');
      numbers[label].push(await page.evaluate(() => window.vitals));
      await context.close();
    }
    const {page,context} = await sample(390,844,'light',{mobileProfile:true});
    numbers[label+'Throttled'] = await page.evaluate(()=>window.vitals);
    await context.close();
  }
  root = current;
  for (const [name,width,height,theme,options] of [
    ['mobile',390,844,'light',{}],['tablet',768,1024,'dark',{disableGL:true}],
    ['desktop',1440,900,'light',{}],['reduced-dark',1440,900,'dark',{reduce:true}]]) {
    console.log('Checking',name);
    const {page,context}=await sample(width,height,theme,options);
    assert.equal(await page.$eval('html', e=>e.dataset.theme),theme);
    const contrast = await page.evaluate(() => {
      const ctx = document.createElement('canvas').getContext('2d', {willReadFrequently:true});
      function luminance(color) {
        ctx.fillStyle = color; ctx.fillRect(0,0,1,1);
        const [r,g,b] = Array.from(ctx.getImageData(0,0,1,1).data, n => {
          const c=n/255; return c<=.04045 ? c/12.92 : ((c+.055)/1.055)**2.4;
        });
        return .2126*r + .7152*g + .0722*b;
      }
      return [['.hero-copy p','.hero'],['.launch','.launch'],['.instrument small','.observatory'],
        ['.git-link','.observatory']].map(([text,surface]) => {
        const a=luminance(getComputedStyle(document.querySelector(text)).color);
        const b=luminance(getComputedStyle(document.querySelector(surface)).backgroundColor);
        return Number(((Math.max(a,b)+.05)/(Math.min(a,b)+.05)).toFixed(2));
      });
    });
    assert.ok(contrast.every(ratio => ratio>=4.5), JSON.stringify(contrast));
    numbers[theme+'Contrast'] = contrast;
    assert.equal(await page.evaluate(()=>performance.getEntriesByType('resource')
      .some(entry=>/\/(api|delivery)\//.test(new URL(entry.name).pathname))),false);
    if(options.reduce || options.disableGL) {
      assert.equal(await page.$('canvas.drawn'),null);
      assert.equal(await page.$eval('.flow-still',el=>el.complete && el.naturalWidth>0 && getComputedStyle(el).opacity==='1'),true);
    } else {
      await page.waitForSelector('canvas.drawn', {timeout:10000});
    }
    await page.screenshot({path:resolve(artifacts,name+'.png')});
    if (name==='desktop') {
      await page.keyboard.press('Tab');
      assert.equal(await page.evaluate(()=>document.activeElement.textContent),'Skip to content');
      await page.keyboard.press('Enter');
      assert.equal(await page.evaluate(()=>document.activeElement.id),'main');
      await page.click('.play');
      await page.waitForSelector('.play[aria-label="Play illustration"]');
      await page.click('.play');
      await page.waitForSelector('.play[aria-label="Pause illustration"]');
      const glLoss=await page.evaluate(()=>{
        const ext=document.querySelector('canvas').getContext('webgl2')?.getExtension('WEBGL_lose_context');
        ext?.loseContext();window.restore=()=>ext?.restoreContext();return Boolean(ext);
      });
      assert.ok(glLoss);
      await page.waitForSelector('canvas:not(.drawn)');
      await page.evaluate(()=>window.restore());
      await page.waitForSelector('canvas.drawn');
      await page.click('.appearance');
      await page.waitForSelector('html[data-theme="dark"]');
      assert.equal(await page.$eval('html',e=>e.dataset.theme),'dark');
      await page.click('a[href="#instruments"]');
      await page.waitForFunction(()=>location.hash==='#instruments' && scrollY>0);
      await page.screenshot({path:resolve(artifacts,'instruments-and-method.png'), fullPage:true});
      await page.click('.instrument');
      await page.waitForFunction(()=>location.pathname==='/commits');
      assert.equal(await page.$('canvas'),null);
      await page.goBack({waitUntil:'networkidle0'});
      assert.equal(await page.$eval('h1', el=>el.textContent.includes('rhythm')),true);
      await page.goForward({waitUntil:'networkidle0'});
      await page.reload({waitUntil:'networkidle0'});
      await page.waitForSelector('[data-freshness]');
      await page.goto(origin+'/dashboard',{waitUntil:'networkidle0'});
      await page.waitForFunction(()=>document.body.textContent.includes('No eligible data'));
      await page.screenshot({path:resolve(artifacts,'dashboard-withdrawn.png')});
      assert.equal(await page.$('[data-activity]'),null);
      await page.waitForFunction(()=>document.body.textContent.includes('withdrawn this snapshot'));
    }
    await context.close();
  }
  assert.deepEqual(errors,[]);
  console.log(JSON.stringify(numbers));
  await writeFile(resolve(artifacts,'metrics.json'),JSON.stringify(numbers,null,2));
} finally {
  await browser?.close();
  server.closeAllConnections(); server.close();
}
