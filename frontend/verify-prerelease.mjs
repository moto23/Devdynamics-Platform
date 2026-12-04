import assert from 'node:assert/strict';
import {createServer} from 'node:https';
import {readFile} from 'node:fs/promises';
import {extname, resolve, sep} from 'node:path';
import {createHash, X509Certificate} from 'node:crypto';
import {chromium} from 'playwright';

const tls = process.env.REHEARSAL_TLS;
const cert = await readFile(resolve(tls,'cert.pem'));
const pin = createHash('sha256').update(new X509Certificate(cert).publicKey.export({type:'spki',format:'der'})).digest('base64');
const port = Number(process.argv[2]);
assert.ok(Number.isInteger(port) && port > 0 && port <= 65535);
const operator = 'https://127.0.0.1:'+port;
const candidate = resolve('frontend/dist/static/browser');
const previous = resolve(process.env.ROLLBACK_BUILD);
let root = candidate;
const mime = {'.js':'text/javascript','.html':'text/html','.css':'text/css','.svg':'image/svg+xml','.woff2':'font/woff2'};
let withdrawals = 0;
const server = createServer({cert,key:await readFile(resolve(tls,'key.pem'))},async(req,res)=>{
  const path = new URL(req.url,'https://localhost').pathname;
  res.setHeader('Cache-Control','no-store');
  if (path.startsWith('/delivery/')) {
    res.setHeader('Content-Type','application/json');
    if (path==='/delivery/manifest.json') {withdrawals++; return res.end('{"schemaVersion":1,"state":"withdrawn"}');}
    if (path==='/delivery/config.json') return res.end(JSON.stringify({publicApiOrigin:operator,operatorOrigin:operator}));
    return res.writeHead(404).end();
  }
  const file=resolve(root,'.'+(extname(path)?path:'/index.html'));
  if (!file.startsWith(root+sep)) return res.writeHead(404).end();
  try {const data=await readFile(file); res.writeHead(200,{'Content-Type':mime[extname(file)]||'application/octet-stream'}).end(data);}
  catch {res.writeHead(404).end();}
});
await new Promise(done=>server.listen(0,'127.0.0.1',done));
const viewer='https://localhost:'+server.address().port;
let browser;
try {
  browser=await chromium.launch({executablePath:'/usr/bin/google-chrome',args:['--ignore-certificate-errors-spki-list='+pin]});
  const ctx=await browser.newContext();
  await ctx.route('**/*',route=>[viewer,operator].includes(new URL(route.request().url()).origin)?route.continue():route.abort());
  const page=await ctx.newPage();
  await page.goto(operator+'/operator');
  const status=(path,method='GET')=>page.evaluate(async({path,method})=>(await fetch(path,{method})).status,{path,method});
  assert.equal(await status('/operator/api/operations'),401);
  assert.equal(await status('/operator/login','POST'),403);
  const session=()=>page.evaluate(async()=>await (await fetch('/operator/session')).json());
  const cookie=async()=>(await ctx.cookies(operator+'/operator/session')).find(c=>c.name==='DD_OPERATOR');
  const before=await cookie() || (await session(),await cookie());
  const token=(await session()).csrfToken;
  await page.getByLabel('Password',{exact:true}).fill('disposable-operator-test');
  await page.getByRole('button',{name:'Sign in',exact:true}).click();
  await page.getByText('Latest success',{exact:true}).waitFor();
  const after=await cookie();
  assert.ok(after?.secure && after.httpOnly && after.sameSite==='Strict' && after.path==='/operator');
  assert.ok(before && before.value!==after.value && token!==(await session()).csrfToken);
  assert.equal(await status('/operator/logout','POST'),403);
  assert.equal(await status('/operator/api/operations'),200);
  assert.equal(await status('/api/v1/operations'),401);
  assert.equal(await status('/api/public/operations'),200);
  assert.ok(!(await ctx.cookies(viewer+'/operator/session')).some(c=>c.name==='DD_OPERATOR'));
  const publicPage=await ctx.newPage();
  const entries=[];
  for (const build of [candidate,previous]) {
    root=build;
    const count=withdrawals;
    await publicPage.goto(viewer+'/dashboard');
    await publicPage.waitForFunction(()=>document.querySelector('[data-freshness]')?.textContent.includes('withdrawn'));
    assert.ok(withdrawals>count);
    assert.equal(await publicPage.locator('[data-activity]').count(),0);
    entries.push(await publicPage.locator('script[type=module][src]').first().getAttribute('src'));
    assert.equal(await publicPage.evaluate(async url=>{
      try {await fetch(url+'/operator/api/operations',{credentials:'include'});return 'readable';}
      catch {return 'blocked';}
    },operator),'blocked');
  }
  assert.notEqual(entries[0],entries[1]);
  await page.getByRole('button',{name:'Sign out'}).click();
  await page.getByRole('button',{name:'Sign in',exact:true}).waitFor();
  assert.equal(await status('/operator/api/operations'),401);
  console.log('HTTPS rehearsal passed: session rotation, cookie isolation, CSRF, API boundaries, sign-out, withdrawn pointer across static rollback',entries);
} finally {await browser?.close();server.closeAllConnections();await new Promise(done=>server.close(done));}
