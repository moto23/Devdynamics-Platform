import assert from 'node:assert/strict';
import test from 'node:test';
import {activityParams,atlas,cohort,coverageList,date,edge,filterError,filters,hit,login,operations,reference,snapshotDays} from './src/intelligence-contract.ts';

test('UTC ranges include both endpoints, through defaults in UTC and legacy to links work',()=>{
  const make=s=>filters(new URLSearchParams(s),Date.parse('2026-03-01T00:05:00Z'));
  assert.equal(make('').from,'2026-01-31');
  assert.equal(make('to=2024-02-29').through,'2024-02-29');
  assert.equal(filterError(make('from=2024-01-01&through=2024-12-31')),'');
  for(const q of ['from=2023-12-31&through=2024-12-31','from=2026-02-30','through=1969-01-01','limit=101','limit=0'])
    assert.ok(filterError(make(q)));
  assert.equal(date('2025-02-29'),false);
});
test('activity filters map to supported parameters',()=>{
  const f=filters(new URLSearchParams('from=2024-01-01&through=2024-01-05&repository=Owner/Repo&contributor=Octo&excludeBots=true&limit=100'));
  assert.deepEqual(Object.fromEntries(activityParams(f,true)),{from:f.from,through:f.through,repository:'owner/repo',contributor:'Octo',excludeBots:'true',limit:'100'});
  assert.equal(activityParams(f,false).has('limit'),false);
  assert.ok(filterError({...f,contributor:'fixture@example.test'}));
});
test('only bound public GitHub references are accepted',()=>{
  assert.ok(login('fixture-bot[bot]'));assert.equal(login('two--hyphens'),false);assert.equal(login('name@example.test'),false);
  for(const q of ['#42','pull/42','dependency update','a'.repeat(65)])assert.equal(reference(q),false);
  const row={fullName:'fixture/repo',type:'pull-request',reference:'42',url:'https://github.com/fixture/repo/pull/42',occurredAt:'2026-01-01T00:00:00Z'};
  assert.ok(hit(row,row.fullName,'42'));assert.equal(hit(row,row.fullName,'4'),false);
  assert.equal(hit({...row,url:row.url+'?token=no'},row.fullName,'42'),false);
  assert.equal(hit({...row,type:'commit',reference:'abc',url:'https://github.com/elsewhere/repo/commit/abc'},row.fullName,'ab'),false);
});
test('snapshot days intersect coverage and never synthesize contributor attribution',()=>{
  const f=filters(new URLSearchParams('from=2025-01-01&through=2025-01-05'));
  const repos=[{days:[{date:'2025-01-03',commits:1,opened:2,merged:3}]}];
  const days=snapshotDays(repos,f,'2025-01-03','2025-01-04');
  assert.deepEqual(days.map(d=>[d.day,d.pullRequestsMerged]),[['2025-01-03',3],['2025-01-04',0]]);
  assert.deepEqual(snapshotDays(repos,{...f,excludeBots:true},f.from,f.through),[]);
});
test('malformed live DTOs fail validation; valid empty arrays and null ages remain meaningful',()=>{
  assert.ok(coverageList([]));assert.equal(coverageList([{fullName:'fixture/repo'}]),false);
  assert.equal(edge({contributor:'private@example.test'}),false);assert.equal(cohort({open:-1}),false);
  assert.ok(operations({eligibleRepositories:0,lastSuccess:null}));assert.equal(operations({depth:2,eligibleRepositories:0,lastSuccess:null}),false);
  const f=filters(new URLSearchParams('from=2025-01-01&through=2025-01-01'));
  assert.equal(atlas({source:'GitHub',from:f.from,through:f.through,days:[],repositories:[]},f),false);
});
