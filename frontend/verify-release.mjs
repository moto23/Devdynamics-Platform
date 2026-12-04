// All operator responses and mutations below belong to this disposable loopback fixture.
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {readFile, readdir, mkdir, writeFile} from 'node:fs/promises';
import {resolve, extname, sep} from 'node:path';
import {createRequire} from 'node:module';
import {chromium, firefox, webkit} from 'playwright';

const engine = process.argv[2] || 'chromium';
const artifacts = resolve('../target/phase4c-review',engine);
await mkdir(artifacts,{recursive:true});
const staticRoot = resolve('dist/static/browser'), combined = resolve('dist/devdynamics/browser');
for (const file of await readdir(staticRoot)) if (file.endsWith('.js')) {
  assert.doesNotMatch(await readFile(resolve(staticRoot,file),'utf8'), /\/operator\/(api|session|login|logout)/);
}
const type = {'.js':'text/javascript','.css':'text/css','.html':'text/html','.svg':'image/svg+xml','.woff2':'font/woff2'};
const first = {id:1,fullName:'fixture/observatory',provider:'github',active:true,nickname:'Working copy',notes:'Fixture only',pinned:false,syncIntervalMinutes:30};
const policy = {startDate:null,lookbackDays:30,requestBudget:5,pageBudget:4,recordBudget:100,executionSeconds:60};
const stamp = '2026-01-01T00:00:00Z';
let repos, approved, signed, progress, idle, calls, delayRead, failedHealth, rejected, lastSearch;
function reset() {
  repos=[{...first}]; approved=false; signed=false; progress=null; idle=1200; calls=[]; delayRead=false; failedHealth=false; rejected=false; lastSearch='';
}
reset();
const forbidden=[];
function host(publicOnly) {
  const root=publicOnly ? staticRoot : combined;
  return createServer(async(req,res)=>{
    const url=new URL(req.url,'http://localhost'), path=url.pathname;
    const json=(data,code=200)=>res.writeHead(code,{'Content-Type':'application/json','Cache-Control':'no-store'}).end(JSON.stringify(data));
    if (publicOnly && path.startsWith('/operator/')) {forbidden.push(path);return json({},403);}
    if (path==='/delivery/config.json') return json({publicApiOrigin:'',operatorOrigin:''});
    if (path==='/delivery/manifest.json') return json({schemaVersion:1,state:'withdrawn'});
    if (path.startsWith('/api/')) return json({},503);
    if (path==='/workspace.json') return json({operator:false});
    if (!publicOnly && path.startsWith('/operator/')) {
      const write=req.method!=='GET';
      if (write && req.headers['x-csrf-token']!==(signed?'fixture-authenticated':'fixture-anonymous')) return json({},403);
      if (path==='/operator/session') return json({enabled:true,authenticated:signed,csrfHeader:'X-CSRF-TOKEN',csrfToken:signed?'fixture-authenticated':'fixture-anonymous',
        idleSeconds:idle,absoluteExpiresAt:new Date(Date.now()+3600000).toISOString()});
      let body=''; for await (const part of req) body+=part;
      if (path==='/operator/login') {
        if (new URLSearchParams(body).get('password')!=='fixture-only') return json({},401);
        signed=true;return json(null,204);
      }
      if (!signed || rejected) return json({},401);
      if (path==='/operator/logout') {signed=false;return json(null,204);}
      if (write) calls.push(req.method+' '+path);
      if (path==='/operator/api/operations') {
        if (failedHealth) return json({},503);
        if (delayRead) await new Promise(done=>setTimeout(done,600));
        return json({schedulingEnabled:false,publicationExpected:false,
          ingestionAndPublication:{depth:2,paused:1,recentFailures:0,lastSuccess:stamp,authoritative:stamp,provisional:null,
            outcome:'WITHDRAWN',expiresAt:null,recordedAt:stamp,overdue:false},
          search:{enabled:true,available:true,current:true,revisionLag:0}});
      }
      const base='/operator/api/repositories';
      if (path===base && !write) {
        lastSearch=url.searchParams.get('search');
        return json({items:repos.filter(r=>r.fullName.includes(lastSearch)),page:0,size:25,hasNext:false});
      }
      const data=body ? JSON.parse(body) : {};
      if (path===base && req.method==='POST') {
        const repo={...first,id:2,fullName:data.fullName};repos.push(repo);return json(repo,201);
      }
      const repo=repos.find(r=>r.id===Number(path.split('/')[4]));
      if (!repo) return json({},404);
      if (req.method==='DELETE') {
        if(repo.active || req.headers['x-confirm-repository']!==repo.fullName)return json({},409);
        repos=repos.filter(r=>r!==repo);return json(null,204);
      }
      if(path.endsWith('/activation') || path===base+'/'+repo.id) return json(Object.assign(repo,data));
      if(path.endsWith('/policy')) return json(write ? data : policy);
      if(path.endsWith('/publication')) {approved=data.approved;return json(null,204);}
      if(path.endsWith('/status')) return json({publicationApproved:approved,publicVerifiedAt:null,privateRepository:false,uniqueCommits:12,
        uniquePullRequests:7,schedulingEnabled:false,lastSuccessfulSyncAt:stamp,nextEligibleSyncAt:null});
      if(write) progress={status:path.endsWith('/pause')?'PAUSED':'QUEUED',phase:'COMMITS',requestsAttempted:3,pagesCommitted:1,
        recordsReceived:5,retries:0,failures:0,completedAtUtc:null};
      return progress ? json(progress) : json({},404);
    }
    const file=resolve(root,'.'+(extname(path)?path:'/index.html'));
    if(!file.startsWith(root+sep))return res.writeHead(404).end();
    try {res.writeHead(200,{'Content-Type':type[extname(file)]}).end(await readFile(file));}
    catch {res.end();}
  });
}
const servers=[host(false),host(true)];
const [operator,viewer]=await Promise.all(servers.map(async s=>{await new Promise(done=>s.listen(0,'127.0.0.1',done));return 'http://127.0.0.1:'+s.address().port;}));
const findings=[],screens=[],errors=[];
let browser, activePage, checking;
try {
  const launch = {};
  if (engine === 'chromium' && process.env.CHROME_PATH) launch.executablePath = process.env.CHROME_PATH;
  if (engine === 'firefox' && process.env.DISPLAY) launch.headless = false;
  browser=await ({chromium,firefox,webkit}[engine]).launch(launch);
  const axePath=createRequire(import.meta.url).resolve('axe-core/axe.min.js');
  for(const [width,colorScheme] of [[390,'light'],[768,'dark'],[1440,'light']]) {
    reset();
    const ctx=await browser.newContext({viewport:{width,height:width===390?844:900},colorScheme,reducedMotion:'reduce'});
    const page=await ctx.newPage(); activePage=page;
    page.setDefaultTimeout(8000);
    page.on('pageerror',err=>errors.push(err.message));
    const button=name=>page.getByRole('button',{name,exact:true});
    const wait=text=>page.getByText(text,{exact:true}).first().waitFor();
    async function check(name) {
      checking = {width, colorScheme, name};
      assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false,name+' overflow');
      if (!await page.evaluate(()=>!!window.axe)) await page.addScriptTag({path:axePath});
      const tags=['wcag2a','wcag2aa','wcag21a','wcag21aa','wcag22aa'];
      const filters = engine==='firefox' && name==='sign-in'
        ? await page.evaluate(tags=>window.axe.getRules(tags).map(rule=>({type:'rule',values:[rule.ruleId]})),tags)
        : [{type:'tag',values:tags}];
      const violations=[];
      for (const runOnly of filters) {
        checking.rule=runOnly.type==='rule' ? runOnly.values[0] : undefined;
        const result=await page.evaluate(async runOnly=>(await window.axe.run(document,{runOnly})).violations
          .map(v=>({rule:v.id,targets:v.nodes.map(n=>[n.target,n.failureSummary])})),runOnly);
        violations.push(...result);
      }
      if (violations.length) {findings.push({width,name,violations}); console.log(JSON.stringify(findings.at(-1)));}
      screens.push({width,colorScheme,name});
    }
    for(const path of ['/dashboard','/commits','/contributors','/pulls','/repositories','/search','/system']) {
      await page.goto(viewer+path);await page.locator('main h1').waitFor();
      await page.locator('[data-freshness],.source').first().waitFor();
      await check(path);
    }
    await page.reload();await page.locator('main h1').waitFor();
    // The static build serves the accessible landing and never initializes WebGL in reduced motion.
    await page.goto(viewer+'/');await page.getByRole('heading',{name:/rhythm/}).waitFor();
    await page.locator('img.flow-still').waitFor();
    assert.equal(await page.locator('canvas.drawn').count(),0);
    await check('reduced-motion landing');
    await page.goto(viewer+'/operator?workspace=github');
    await page.locator('main h1').waitFor();
    assert.ok(new URL(page.url()).pathname !== '/operator');
    assert.equal(await page.locator('[name=password]').count(),0);
    await page.goto(operator+'/operator');
    await page.getByLabel('Password',{exact:true}).waitFor();
    await check('sign-in');
    await page.keyboard.press('Tab');assert.equal(await page.evaluate(()=>document.activeElement.textContent),'Skip to content');
    await page.keyboard.press('Enter');assert.equal(await page.evaluate(()=>document.activeElement.id),'main');
    const login=async pass=>{await page.getByLabel('Password',{exact:true}).fill(pass);await button('Sign in').click();};
    await login('wrong');await wait('Sign-in was rejected.');
    await login('fixture-only');await wait('Latest success');
    await check('overview');
    await page.screenshot({path:resolve(artifacts,'overview-'+width+'.png')});
    failedHealth=true;await button('Refresh overview').click();await wait('Operational readings are unavailable. Refresh the overview to retry.');
    failedHealth=false;await button('Refresh overview').click();await wait('Latest success');
    await button('Repositories').click();
    await page.getByLabel('Search registered repositories').fill('observatory');
    await button('Search').click();await wait('Repository search complete.');
    assert.equal(lastSearch,'observatory');
    await page.getByLabel('Working repository').selectOption('1');
    await page.getByLabel('Nickname').fill('Unsaved edit');
    assert.equal(repos[0].nickname,first.nickname);
    await button('Save settings').evaluate(el=>{el.click();el.click();});
    await wait('Repository settings saved.');
    assert.equal(calls.filter(x=>x==='PUT /operator/api/repositories/1').length,1);
    assert.equal(repos[0].nickname,'Unsaved edit');
    await check('repositories');
    await button('Ingestion').click();await wait('Stored commits');
    await check('ingestion');
    await page.getByLabel('Request budget').fill('1');
    await button('Save backfill policy').click();
    assert.equal(await page.getByLabel('Request budget').evaluate(el=>el.validity.valid),false);
    await page.getByLabel('Request budget').fill('6');
    await button('Save backfill policy').click();await wait('Backfill policy saved.');
    await button('Start backfill').click();await wait('Synchronization state refreshed.');
    await button('Pause').click();await wait('PAUSED / COMMITS');
    await button('Resume').click();await wait('QUEUED / COMMITS');
    await button('Publication').click();await button('Approve publication').click();
    await page.getByRole('dialog').waitFor();
    assert.equal(await page.evaluate(()=>document.activeElement.textContent),'Cancel');
    await page.keyboard.press('Escape');
    assert.equal(await page.evaluate(()=>document.activeElement.textContent),'Approve publication');
    await button('Approve publication').click();await button('Confirm approve publication').click();
    await wait('Approved');await check('publication');
    await button('Revoke publication').click();await button('Confirm revoke publication').click();await wait('Withheld');
    await button('Repositories').click();await button('Deactivate').click();await button('Confirm deactivate').click();
    await wait('Inactive repository');await button('Remove permanently').click();
    assert.equal(await button('Confirm remove permanently').isDisabled(),true);
    await page.locator('dialog input').fill(first.fullName);
    await check('delete dialog');await button('Confirm remove permanently').click();await wait('Repository removed.');
    assert.equal(repos.length,0);
    await page.getByText('Register a GitHub repository',{exact:true}).click();
    await page.getByLabel('GitHub owner/name').fill('fixture/new');
    await button('Verify and register').click();await wait('Repository registered.');
    await button('Overview').click();delayRead=true;await button('Refresh overview').click();await button('Sign out').click();
    await button('Sign in').waitFor();
    await page.waitForTimeout(650);
    assert.equal(await page.getByText('fixture/new',{exact:true}).count(),0);
    assert.equal(await button('Refresh overview').count(),0);
    delayRead=false;await login('fixture-only');await wait('Latest success');
    rejected=true;await button('Refresh overview').click();await button('Check session').waitFor();
    assert.equal(await button('Sign out').count(),0);
    rejected=false;idle=1;await button('Check session').click();await wait('Latest success');
    await button('Check session').waitFor();assert.equal(await page.getByText('PR watermark',{exact:true}).count(),0);
    await ctx.close();
  }
  console.log(JSON.stringify({engine,version:browser.version(),screens:screens.length,findings,errors,forbidden}));
  await writeFile(resolve(artifacts,'checks.json'),JSON.stringify({engine,version:browser.version(),screens,findings,errors,forbidden},null,2));
  assert.deepEqual(errors,[]);assert.deepEqual(forbidden,[]);assert.deepEqual(findings,[]);
} catch (failure) {
  console.error(JSON.stringify({engine, checking, completed:screens.at(-1), error:String(failure), errors}));
  if (activePage && !activePage.isClosed()) {
    console.error(JSON.stringify({engine,completed:screens.at(-1),errors,form:await activePage.evaluate(()=>({
      heading:document.querySelector('main h2')?.textContent,selected:document.querySelector('.registry select')?.value,
      status:document.querySelector('.notice')?.textContent,alert:document.querySelector('.problem')?.textContent
    })).catch(()=>null)}));
    await activePage.screenshot({path:resolve(artifacts,'failure.png'),timeout:3000}).catch(()=>{});
  }
  throw failure;
} finally {await browser?.close();for(const s of servers){s.closeAllConnections();s.close();}}
