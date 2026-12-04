import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { extname, resolve, sep } from 'node:path';
import puppeteer from 'puppeteer-core';

const roots = process.argv.length === 4
  ? [['baseline',resolve(process.argv[2])],['candidate',resolve(process.argv[3])]]
  : [['candidate',resolve(process.argv[2] || 'dist/static/browser')]];
let root;
const mime = { '.html':'text/html', '.js':'text/javascript', '.css':'text/css', '.svg':'image/svg+xml', '.woff2':'font/woff2' };
const server = createServer(async (req,res) => {
  const pathname = new URL(req.url, 'http://localhost').pathname;
  const file = resolve(root, '.' + (pathname === '/' ? '/index.html' : pathname));
  if (!file.startsWith(root + sep)) return res.writeHead(404).end();
  try {
    const data = await readFile(file);
    res.writeHead(200, {'Content-Type': mime[extname(file)], 'Cache-Control':'no-store'}).end(data);
  } catch { res.writeHead(404).end(); }
});
const executablePath = [process.env.CHROME_PATH,'/usr/bin/google-chrome','C:/Program Files/Google/Chrome/Application/chrome.exe'].find(p=>p && existsSync(p));
await new Promise(done=>server.listen(0,'127.0.0.1',done));
let browser;
try {
  browser = await puppeteer.launch({executablePath, args:['--no-sandbox','--enable-unsafe-swiftshader']});
  const visits = Array.from({length:5}, (_,i) => i % 2 === 0 ? roots : [...roots].reverse()).flat();
  for (const [build, directory] of visits) {
    root = directory;
    const context = await browser.createBrowserContext();
    const page = await context.newPage();
    await page.setViewport({width:390,height:844,isMobile:true,hasTouch:true});
    await page.emulateMediaFeatures([{name:'prefers-color-scheme',value:'light'},{name:'prefers-reduced-motion',value:'no-preference'}]);
    const client = await page.createCDPSession();
    await client.send('Network.enable');
    await client.send('Network.emulateNetworkConditions',{offline:false,latency:80,downloadThroughput:500000,uploadThroughput:125000});
    await client.send('Emulation.setCPUThrottlingRate',{rate:4});
    await page.evaluateOnNewDocument(()=>{
      window.metrics={cls:0};
      new PerformanceObserver(entries=>{
        const e=entries.getEntries().at(-1);
        Object.assign(window.metrics,{lcp:e.startTime,el:e.element?.tagName,clsName:e.element?.className});
      }).observe({type:'largest-contentful-paint',buffered:true});
      new PerformanceObserver(entries=>{for(const e of entries.getEntries()) if(!e.hadRecentInput) window.metrics.cls+=e.value;})
        .observe({type:'layout-shift',buffered:true});
    });
    await page.goto('http://127.0.0.1:'+server.address().port,{waitUntil:'networkidle0'});
    await page.waitForSelector('canvas.drawn');
    const sample = await page.evaluate(()=>({...window.metrics, posterEnd:Math.round(performance.getEntriesByType('resource').find(e=>e.name.endsWith('flow-study.svg'))?.responseEnd)}));
    if (!(sample.lcp > 0)) throw new Error('Missing LCP entry');
    console.log(JSON.stringify({build, browser:await browser.version(), ...sample}));
    await context.close();
  }
} finally { await browser?.close(); server.closeAllConnections(); server.close(); }
