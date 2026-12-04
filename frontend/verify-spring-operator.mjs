// Launched by OperatorPostgresTest against its random loopback port and disposable schema.
import assert from 'node:assert/strict';
import {chromium} from 'playwright';

const port=Number(process.argv[2]);
assert.ok(Number.isInteger(port) && port>0 && port<65536);
const origin='http://127.0.0.1:'+port;
const browser=await chromium.launch({executablePath:process.env.CHROME_PATH || '/usr/bin/google-chrome'});
try {
  const context=await browser.newContext();
  const page=await context.newPage();
  page.setDefaultTimeout(10000);
  const issues=[];
  await page.route('**/*',r=>new URL(r.request().url()).origin===origin ? r.continue() : r.abort());
  page.on('pageerror',e=>issues.push(e.message));
  const button=name=>page.getByRole('button',{name,exact:true});
  const wait=text=>page.getByText(text,{exact:true}).first().waitFor();
  assert.equal((await context.request.get(origin+'/operator/api/operations')).status(),401);
  await page.goto(origin+'/operator');
  await page.getByLabel('Password',{exact:true}).fill('disposable-operator-test');
  await button('Sign in').click();await wait('Latest success');
  const cookies=await context.cookies(origin+'/operator/session');
  assert.ok(cookies.some(c=>c.name==='DD_OPERATOR' && c.httpOnly && c.secure && c.sameSite==='Strict' && c.path==='/operator'));
  await page.reload();await wait('Latest success');
  await button('Repositories').click();
  await page.getByText('Register a GitHub repository',{exact:true}).click();
  await page.getByLabel('GitHub owner/name').fill('fixture/release');
  await button('Verify and register').click();await wait('Repository registered.');
  await page.getByLabel('Nickname').fill('Release fixture');
  await button('Save settings').click();await wait('Repository settings saved.');
  await button('Ingestion').click();await button('Start backfill').click();await wait('Synchronization state refreshed.');
  await button('Pause').click();await page.getByText(/^PAUSED \/ /).waitFor();
  await button('Resume').click();await page.getByText(/^QUEUED \/ /).waitFor();
  await button('Publication').click();await button('Approve publication').click();await button('Confirm approve publication').click();
  await wait('Approved');
  const listing=await context.request.get(origin+'/api/public/repositories');
  assert.equal(listing.status(),200);assert.doesNotMatch(await listing.text(),/fixture\/release/);
  await button('Revoke publication').click();await button('Confirm revoke publication').click();await wait('Withheld');
  await button('Repositories').click();await button('Deactivate').click();await button('Confirm deactivate').click();
  await wait('Inactive repository');await button('Remove permanently').click();
  await page.locator('dialog input').fill('fixture/release');
  await button('Confirm remove permanently').click();await wait('Repository removed.');
  await button('Sign out').click();await button('Sign in').waitFor();
  assert.equal((await context.request.get(origin+'/operator/api/operations')).status(),401);
  assert.deepEqual(issues,[]);
  console.log('Combined Angular build passed browser session, repository, ingestion, publication and sign-out checks against Spring and PostgreSQL.');
} finally {await browser.close();}
