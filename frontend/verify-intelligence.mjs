import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {createHash} from 'node:crypto';
import {readFile,mkdir} from 'node:fs/promises';
import {existsSync} from 'node:fs';
import {resolve,sep,extname} from 'node:path';
import puppeteer from 'puppeteer-core';
import {createRequire} from 'node:module';
import {fixture} from './snapshot-fixture.mjs';

// Deterministic isolated browser fixtures. No hosted endpoints or credentials.
const combined=process.argv.includes('--combined');
const dir=resolve(combined?'dist/devdynamics/browser':'dist/static/browser');
const shots=resolve(combined?'../target/public-correction-review':'../target/phase4b-screenshots');
await mkdir(shots,{recursive:true});
const snap=fixture(), repo='fixture/repo', today=snap.coverageStart;
const bytes=JSON.stringify(snap);
const manifest={schemaVersion:1,state:'published',id:snap.id,expiresAt:snap.expiresAt,generatedAt:snap.generatedAt,
  sha256:createHash('sha256').update(bytes).digest('hex')};
let coverageExpiry=snap.expiresAt;
let pointer=manifest, mode='live', revoked=false, slow=false, searchUnsafe=false;
const calls=[], forbidden=[], errors=[];
const stamp=snap.generatedAt;
const coverage={fullName:repo,url:'https://github.com/'+repo,publicVerifiedAt:stamp,publicationExpiresAt:snap.expiresAt,
  lastSuccessfulSync:stamp,commitsCoveredThrough:stamp,pullsCoveredThrough:null,
  firstObservedCommit:stamp,lastObservedCommit:stamp,firstObservedPull:stamp,lastObservedPull:stamp};
const edge={repositoryNode:'github:repo:12',contributorNode:'github:contributor:22',edgeId:'github:edge:12:22',
  repository:repo,contributor:'fixture-dev',bot:false,commits:8,pullRequests:3};
const cohort={fullName:repo,open:1,merged:3,closed:1,oldestOpenHours:10,medianOpenHours:10,medianMergeHours:30,
  p95MergeHours:200,mergedUnderOneDay:1,mergedOneToThreeDays:1,mergedThreeToSevenDays:0,mergedAtLeastSevenDays:1};
const mime={'.js':'text/javascript','.html':'text/html','.css':'text/css','.svg':'image/svg+xml','.woff2':'font/woff2'};
const server=createServer(async(req,res)=>{
  const u=new URL(req.url,origin), path=u.pathname, p=u.searchParams;
  const other='fixture/atlas', scoped=p.get('repository');
  const eligible=revoked?[]:[repo,other].filter(name=>!scoped || name===scoped);
  const covered=eligible.map(fullName=>({...coverage,fullName,url:'https://github.com/'+fullName,publicationExpiresAt:coverageExpiry}));
  const json=(data,status=200)=>res.writeHead(status,{'Content-Type':'application/json','Cache-Control':'no-store'}).end(JSON.stringify(data));
  if(path==='/delivery/config.json')return json({operatorOrigin:'',publicApiOrigin:origin});
  if(path==='/delivery/manifest.json')return json(pointer);
  if(path.startsWith('/delivery/snapshot-'))return json(snap);
  if(path.startsWith('/api/') || path.startsWith('/operator')){
    if(req.method!=='GET' || !path.startsWith('/api/public/') || req.headers.cookie || req.headers.authorization ||
        req.headers['x-admin-key'])forbidden.push(path);
    calls.push(u);
    if(mode==='offline')return json({},503);
    if(path.endsWith('/snapshot'))return combined?json(revoked?{...snap,repositories:[]}:snap):json({},503);
    if(path.endsWith('/coverage'))return json(covered);
    if(path.endsWith('/operations'))return json({eligibleRepositories:eligible.length,lastSuccess:revoked?null:stamp});
    if(path.endsWith('/constellation')){
      if(slow || p.get('contributor')==='older'){const t=setTimeout(()=>json([edge]),5000);res.once('close',()=>clearTimeout(t));return;}
      const second={...edge,repository:other,repositoryNode:'github:repo:13',edgeId:'github:edge:13:22',commits:2,pullRequests:0};
      const bot={...second,contributorNode:'github:contributor:23',edgeId:'github:edge:13:23',contributor:'fixture-bot[bot]',bot:true,commits:1};
      const edges=[edge,second,bot].filter(e=>eligible.includes(e.repository) && (!p.get('contributor') || e.contributor===p.get('contributor')) &&
        (!e.bot || p.get('excludeBots')!=='true'));
      return json(mode==='invalid'?[{...edge,contributor:'bad@test.local'}]:edges);
    }
    if(path.endsWith('/atlas')){
      const days=[];for(let t=Date.parse(p.get('from'));t<=Date.parse(p.get('through'));t+=86400000)
        days.push({day:new Date(t).toISOString().slice(0,10),commits:2,pullRequestsOpened:3,pullRequestsMerged:1});
      return json({source:'GitHub',from:p.get('from'),through:p.get('through'),days,repositories:covered});
    }
    if(path.endsWith('/pr-intelligence'))return json(eligible.map(fullName=>({...cohort,fullName})));
    if(path.endsWith('/commit-history')){
      const offset=Number(p.get('offset'));
      const rows=eligible.includes(repo)?Array.from({length:offset?1:25},(_,i)=>({
        fullName:repo,sha:(offset+i+1).toString(16).padStart(4,'0').padEnd(40,'a'),contributor:'fixture-dev',committedAt:stamp
      })):[];
      return json({items:rows,hasNext:!offset && rows.length===25});
    }
    if(path.endsWith('/pr-history'))return json({items:eligible.map(fullName=>({
      fullName,number:42,contributor:'fixture-dev',createdAt:stamp,mergedAt:stamp,state:'merged'
    })),hasNext:false});
    if(path.endsWith('/contributor-rankings'))return json(eligible.length?[{
      contributor:'fixture-dev',bot:false,commits:8,pullRequests:3
    }]:[]);
    if(path.endsWith('/search'))return json(p.get('q')==='999'?[]:[{type:'pull-request',reference:'42',occurredAt:stamp,fullName:repo,
      url:searchUnsafe?'https://example.invalid/':'https://github.com/'+repo+'/pull/42'}]);
    forbidden.push(path);return json({},404);
  }
  const file=resolve(dir,'.'+(extname(path)?path:'/index.html'));if(!file.startsWith(dir+sep))return res.writeHead(404).end();
  try{const b=await readFile(file);res.writeHead(200,{'Content-Type':mime[extname(file)]??'application/octet-stream'}).end(b);}
  catch {res.writeHead(404).end();}
});
await new Promise(done=>server.listen(0,'127.0.0.1',done));
const origin='http://127.0.0.1:'+server.address().port;
const executablePath=[process.env.CHROME_PATH,'/usr/bin/google-chrome','/usr/bin/chromium',
  'C:/Program Files/Google/Chrome/Application/chrome.exe'].find(p=>p && existsSync(p));
let browser;
try{
  browser=await puppeteer.launch({executablePath,args:['--no-sandbox']});
  const page=await browser.newPage();page.on('pageerror',e=>errors.push(e.message));
  await page.evaluateOnNewDocument(()=>{
    document.cookie='fixture_session=public-requests-must-omit';
    window.cancelled=[];window.started=[];
    const fetch=window.fetch.bind(window);
    window.fetch=(url,options)=>{
      window.started.push(String(url));
      options?.signal?.addEventListener('abort',()=>window.cancelled.push(String(url)),{once:true});
      return fetch(url,options);
    };
  });
  const visit=path=>page.goto(origin+path,{waitUntil:'domcontentloaded'});
  const wait=phrase=>page.waitForFunction(t=>document.querySelector('dd-public-analysis')?.textContent.includes(t),{},phrase);
  const retry=()=>page.click('.source button');
  const single='?from='+today+'&through='+today+'&repository=fixture%2Frepo';
  if(combined){
    await page.setViewport({width:1440,height:900});
    await visit('/dashboard');
    await page.waitForSelector('[data-activity] dd');
    assert.match(await page.$eval('main',n=>n.innerText),/Engineering overview/);
    assert.doesNotMatch(await page.$eval('body',n=>n.innerText),/Demo workspace|sample data/i);
    await page.screenshot({path:resolve(shots,'fixture-overview-desktop.png'),fullPage:true});
    await page.setViewport({width:390,height:844});
    await visit('/commits'+single);
    await page.waitForSelector('.activity-table tbody a');
    assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false);
    await page.screenshot({path:resolve(shots,'fixture-commit-history-mobile.png'),fullPage:true});
    await page.click('.history-pages button:last-child');
    await page.waitForFunction(()=>document.querySelector('.history-pages span')?.textContent.includes('Page 2') &&
      document.querySelectorAll('.activity-table tbody tr').length===1);
    assert.ok(calls.some(u=>u.pathname.endsWith('/commit-history') && u.searchParams.get('offset')==='25'));
    await visit('/pulls'+single);
    await page.waitForSelector('.activity-table tbody a[href$="/pull/42"]');
    await visit('/contributors'+single);
    await page.waitForSelector('.activity-table tbody a[href="https://github.com/fixture-dev"]');
    revoked=true;
    await page.setViewport({width:1440,height:900});
    await visit('/dashboard');
    await page.waitForFunction(()=>document.querySelector('[data-freshness]')?.textContent.includes('No eligible data'));
    assert.equal(await page.$('[data-activity]'),null);
    await page.screenshot({path:resolve(shots,'public-dashboard-unavailable.png'),fullPage:true});
    assert.deepEqual(forbidden,[]);assert.deepEqual(errors,[]);
    console.log('Combined build passed same-origin public dashboard, mobile history, pagination, PRs and rankings.');
  } else {
  async function auditPopulated(route) {
    await page.addScriptTag({path:createRequire(import.meta.url).resolve('axe-core/axe.min.js')});
    const findings=await page.evaluate(async()=>(await window.axe.run(document,{
      runOnly:{type:'tag',values:['wcag2a','wcag2aa','wcag21a','wcag21aa','wcag22aa']}
    })).violations.map(v=>({id:v.id,targets:v.nodes.map(n=>[n.target,n.failureSummary])})));
    assert.deepEqual(findings,[],route);
  }
  const timings=[];
  for(const width of [390,768,1440]){
    await page.setViewport({width,height:900});
    await visit('/contributors'+single+'&excludeBots=true&limit=12');
    await page.waitForSelector('dd-public-analysis h1');
    const shellMs=await page.evaluate(()=>Math.round(performance.now()));
    await page.waitForSelector('svg g[role=button]');
    timings.push({width,shellMs,relationshipMs:await page.evaluate(()=>Math.round(performance.now()))});
    assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false);
    assert.equal(await page.$('canvas'),null);
    await page.$eval('svg g[role=button]:last-child',node=>node.focus());await page.keyboard.press('Enter');await wait('Selected · fixture-dev');
    await page.screenshot({path:resolve(shots,'relationships-'+width+'.png'),fullPage:true});
    await auditPopulated('/contributors');
    await page.focus('dd-relationships tbody button');await page.keyboard.press('Space');await wait('Selected · fixture/repo');
  }
  for (const width of [390,768,1440]) {
    await page.setViewport({width,height:900});
    for (const [path,selector] of [['/commits'+single,'.calendar button'],['/pulls'+single,'.cohort'],
      ['/repositories','.coverage dl'],['/system','.analysis dl'],['/search?repository=fixture%2Frepo&q=42','.matches a']]) {
      await visit(path);
      await page.waitForSelector(selector);
      await auditPopulated(path);
      assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false,path+' overflow at '+width);
    }
  }
  assert.ok(calls.some(u=>u.pathname.endsWith('/constellation') && u.searchParams.get('excludeBots')==='true' && u.searchParams.get('limit')==='12'));
  await visit('/contributors');await wait('fixture-bot[bot]');
  assert.equal(await page.$$eval('dd-relationships tbody tr',rows=>rows.length),3);
  assert.ok(await page.$$eval('dd-relationships svg path',paths=>new Set(paths.map(p=>p.getAttribute('stroke-width'))).size>1));
  await page.click('input[name=excludeBots]');await page.click('form.filters button[type=submit]');
  await page.waitForFunction(()=>document.querySelectorAll('dd-relationships tbody tr').length===2);
  assert.equal(await page.$eval('dd-relationships',e=>e.textContent.includes('[bot]')),false);
  await visit('/pulls');await page.waitForFunction(()=>document.querySelectorAll('.cohort').length===2);
  await visit('/commits'+single+'&contributor=fixture-dev');await page.waitForSelector('.calendar button');
  await page.click('.calendar button');await wait('2 commits · 3 PRs opened · 1 PRs merged');
  await page.reload();await wait('Public verification');assert.ok(page.url().includes('day='));
  await visit('/pulls'+single);await wait('95th percentile');await wait('200 h');
  await visit('/system');await wait('Eligible repositories');await wait('PRs covered through');
  await visit('/search?repository=fixture%2Frepo&q=42');await page.waitForSelector('.matches a');
  assert.equal(await page.$eval('.matches a',a=>a.href),'https://github.com/'+repo+'/pull/42');
  searchUnsafe=true;await retry();await wait('could not be verified');assert.equal(await page.$('.matches a'),null);
  await visit('/search?repository=fixture%2Frepo&q=999');await wait('No matching public references');
  await visit('/contributors'+single+'&contributor=absent');await wait('No relationships matched');await wait('Empty');
  mode='invalid';await visit('/contributors'+single);await wait('could not be verified');assert.equal(await page.$('dd-relationships'),null);
  mode='live';slow=true;await retry();await wait('could not be verified');slow=false;
  await page.evaluate(()=>{const f=document.querySelector('form.filters');f.elements.contributor.value='older';f.requestSubmit();});
  await page.waitForFunction(()=>location.search.includes('contributor=older'));
  await page.waitForFunction(()=>performance.getEntriesByType('resource').some(r=>r.name.includes('/coverage')));
  await page.waitForFunction(()=>window.started.some(u=>u.includes('constellation') && u.includes('contributor=older')));
  await page.evaluate(()=>{const f=document.querySelector('form.filters');f.elements.contributor.value='fixture-dev';f.requestSubmit();});
  await page.waitForSelector('dd-relationships');assert.ok(await page.evaluate(()=>window.cancelled.some(u=>u.includes('contributor=older'))));
  mode='offline';await visit('/commits'+single);await wait('6 commits · 3 PRs opened · 1 PRs merged');await wait('Live API unavailable');
  await visit('/commits'+single+'&excludeBots=true');await wait('require live GitHub attribution');assert.equal(await page.$('.calendar'),null);
  mode='live';await visit('/contributors'+single);await page.waitForSelector('dd-relationships');
  revoked=true;await retry();await wait('No relationships matched');
  assert.equal(await page.$('dd-relationships'),null);
  mode='offline';await page.click('nav a[href="/commits"]');await wait('Live API unavailable');
  assert.equal(await page.$('.calendar'),null,'An older snapshot must not restore a revoked repository on route change');
  mode='live';revoked=false;await visit('/contributors'+single);await page.waitForSelector('dd-relationships');
  pointer={schemaVersion:1,state:'withdrawn'};await page.evaluate(()=>document.dispatchEvent(new Event('visibilitychange')));
  await wait('Withdrawn');assert.equal(await page.$('dd-relationships'),null);
  for(const path of ['/commits','/pulls','/repositories','/system','/search']){
    await visit(path);await wait('Withdrawn');
    assert.equal(await page.$('.calendar,.cohort,.matches a,dd-relationships,.coverage a'),null);
  }
  pointer=manifest;revoked=true;await visit('/contributors'+single);await wait('No relationships matched');
  assert.equal(await page.$('dd-relationships'),null);
  revoked=false;
  await visit('/commits?from=2024-01-01&through=2025-01-01');
  await wait('1 to 366 days');assert.equal(await page.$('.calendar'),null);
  // Expire authoritative coverage while an older, longer-lived snapshot is still on disk.
  coverageExpiry=new Date(Date.now()+1800).toISOString();
  await visit('/contributors'+single);await page.waitForSelector('dd-relationships');
  await wait('last live reading expired');assert.equal(await page.$('dd-relationships'),null);
  await retry();await wait('No relationships matched');
  // A newly visited atlas must suppress the expired publication and its fixture counts.
  pointer={...manifest,generatedAt:new Date(Date.now()-120000).toISOString(),expiresAt:new Date(Date.now()-60000).toISOString()};
  mode='offline';await visit('/commits'+single);await wait('Expired');assert.equal(await page.$('.calendar'),null);
  pointer=manifest;mode='live';coverageExpiry=snap.expiresAt;
  await visit('/contributors'+single);await page.waitForSelector('dd-relationships');
  // A route change while a delayed request is in flight must cancel that request.
  await page.evaluate(()=>{const f=document.querySelector('form.filters');f.elements.contributor.value='older';f.requestSubmit();});
  await page.waitForFunction(()=>location.search.includes('contributor=older'));
  await page.waitForFunction(()=>window.started.some(u=>u.includes('constellation') && u.includes('contributor=older')));
  await page.click('nav a[href="/pulls"]');await wait('PR creation cohorts');
  assert.ok(await page.evaluate(()=>window.cancelled.some(u=>u.includes('contributor=older'))));
  console.log('Loopback observation timings in milliseconds:',JSON.stringify(timings));
  assert.deepEqual(forbidden,[]);assert.deepEqual(errors,[]);
  console.log('Isolated Chrome passed 390/768/1440, graph keyboard selection, deep links, live endpoints, cancellation, timeout, fallback, revocation and withdrawal.');
  }
}finally{await browser?.close();server.closeAllConnections();server.close();}
