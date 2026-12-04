import type { RepositorySnapshot } from './snapshot-contract';

export interface Filters {
  from: string; through: string; repository: string; contributor: string; excludeBots: boolean; limit: number;
}
export interface Coverage {
  fullName: string; url: string; publicVerifiedAt: string; publicationExpiresAt: string;
  lastSuccessfulSync: string | null; commitsCoveredThrough: string | null; pullsCoveredThrough: string | null;
  firstObservedCommit: string | null; lastObservedCommit: string | null;
  firstObservedPull: string | null; lastObservedPull: string | null;
}
export interface ActivityDay { day: string; commits: number; pullRequestsOpened: number; pullRequestsMerged: number }
export interface Atlas { source: 'GitHub'; from: string; through: string; days: ActivityDay[]; repositories: Coverage[] }
export interface Edge {
  repositoryNode: string; contributorNode: string; edgeId: string; repository: string; contributor: string;
  bot: boolean; commits: number; pullRequests: number;
}
export interface Cohort {
  fullName: string; open: number; merged: number; closed: number; oldestOpenHours: number | null;
  medianOpenHours: number | null; medianMergeHours: number | null; p95MergeHours: number | null;
  mergedUnderOneDay: number; mergedOneToThreeDays: number; mergedThreeToSevenDays: number; mergedAtLeastSevenDays: number;
}
export interface Operations { eligibleRepositories: number; lastSuccess: string | null }
export interface Hit { type: 'commit' | 'pull-request'; reference: string; occurredAt: string; fullName: string; url: string }
export interface CommitEntry { fullName: string; sha: string; contributor: string | null; committedAt: string }
export interface PullEntry {
  fullName: string; number: number; contributor: string | null; createdAt: string; mergedAt: string | null;
  state: 'open' | 'closed' | 'merged';
}
export interface History<T> { items: T[]; hasNext: boolean }
export interface Ranking { contributor: string; bot: boolean; commits: number; pullRequests: number }

export const DAY = 86_400_000;
export const utc = (time: number) => new Date(time).toISOString().slice(0,10);
export const repositoryName = (v: unknown): v is string => typeof v === 'string' &&
  /^[a-z0-9][a-z0-9-]{0,38}\/(?!\.{1,2}$)[a-z0-9._-]{1,100}$/.test(v);
export const login = (v: unknown): v is string => typeof v === 'string' &&
  /^(?!.*--)[a-z\d](?:[a-z\d-]{0,37}[a-z\d])?(?:\[bot\])?$/i.test(v);
export const reference = (v: string) => /^[a-f\d]{1,64}$/i.test(v);
export const date = (v: string) => /^\d{4}-\d\d-\d\d$/.test(v) && Number.isFinite(Date.parse(v)) && utc(Date.parse(v)) === v;
export function filters(params: {get(key:string):string|null}, now = Date.now()): Filters {
  const through = params.get('through') ?? params.get('to') ?? utc(now);
  return {
    through, from: params.get('from') ?? (date(through) ? utc(Date.parse(through)-29*DAY) : ''),
    repository: (params.get('repository') ?? '').trim().toLowerCase(),
    contributor: (params.get('contributor') ?? '').trim(), excludeBots: params.get('excludeBots') === 'true',
    limit: Number(params.get('limit') ?? 40)
  };
}
export function filterError(f: Filters) {
  if (!date(f.from) || !date(f.through) || f.from < '1970-01-01' || f.from > f.through ||
      Date.parse(f.through)-Date.parse(f.from) >= DAY*366) return 'Choose an inclusive UTC range of 1 to 366 days.';
  if (f.repository && !repositoryName(f.repository)) return 'Enter a GitHub repository in owner/name format.';
  if (f.contributor && !login(f.contributor)) return 'Enter a public GitHub login.';
  if (!Number.isInteger(f.limit) || f.limit < 1 || f.limit > 100) return 'Choose a limit from 1 to 100.';
  return '';
}
export function activityParams(f: Filters, limited: boolean) {
  const p = new URLSearchParams({from:f.from, through:f.through});
  if (f.repository) p.set('repository',f.repository);
  if (f.contributor) p.set('contributor',f.contributor);
  if (f.excludeBots) p.set('excludeBots','true');
  if (limited) p.set('limit',String(f.limit));
  return p;
}
const object = (v:unknown):v is Record<string,unknown> => typeof v === 'object' && v!==null && !Array.isArray(v);
const count = (v:unknown) => typeof v === 'number' && Number.isSafeInteger(v) && v>=0;
const hours = (v:unknown) => v===null || (typeof v==='number' && Number.isFinite(v) && v>=0);
const instant = (v:unknown):v is string => typeof v==='string' && /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?(?:Z|[+-]\d\d:\d\d)$/.test(v) && Number.isFinite(Date.parse(v));
const nullableInstant = (v:unknown) => v===null || instant(v);
const attributed = (v: unknown) => v === null || login(v);
export function commitEntry(v: unknown): v is CommitEntry {
  return object(v) && repositoryName(v['fullName']) && typeof v['sha'] === 'string' &&
    /^[a-f0-9]{40}(?:[a-f0-9]{24})?$/.test(v['sha']) && attributed(v['contributor']) && instant(v['committedAt']);
}
export function pullEntry(v: unknown): v is PullEntry {
  return object(v) && repositoryName(v['fullName']) && count(v['number']) && v['number'] !== 0 &&
    attributed(v['contributor']) && instant(v['createdAt']) && nullableInstant(v['mergedAt']) &&
    (v['state'] === 'merged' ? v['mergedAt'] !== null : (v['state'] === 'open' || v['state'] === 'closed') && v['mergedAt'] === null);
}
export function ranking(v: unknown): v is Ranking {
  return object(v) && login(v['contributor']) && typeof v['bot'] === 'boolean' && count(v['commits']) && count(v['pullRequests']);
}
export function history<T>(v: unknown, valid: (row: unknown) => row is T, id: (row: T) => string): v is History<T> {
  return object(v) && typeof v['hasNext'] === 'boolean' && list(v['items'], 25, valid, id) &&
    (!v['hasNext'] || v['items'].length === 25);
}
export function list<T>(v:unknown, max:number, valid:(row:unknown)=>row is T, id:(row:T)=>string): v is T[] {
  return Array.isArray(v) && v.length<=max && v.every(valid) && new Set(v.map(id)).size===v.length;
}
export function coverage(v:unknown):v is Coverage {
  return object(v) && repositoryName(v['fullName']) && v['url']==='https://github.com/'+v['fullName'] &&
    instant(v['publicVerifiedAt']) && instant(v['publicationExpiresAt']) &&
    Date.parse(v['publicationExpiresAt']) > Date.parse(v['publicVerifiedAt']) &&
    Date.parse(v['publicationExpiresAt'])-Date.parse(v['publicVerifiedAt']) <= 30*60_000 &&
    ['lastSuccessfulSync','commitsCoveredThrough','pullsCoveredThrough','firstObservedCommit','lastObservedCommit',
      'firstObservedPull','lastObservedPull'].every(k=>nullableInstant(v[k]));
}
export const coverageList = (v:unknown):v is Coverage[] => list(v,100,coverage,r=>r.fullName);
export function atlas(v:unknown,f:Filters):v is Atlas {
  if (!object(v) || v['source']!=='GitHub' || v['from']!==f.from || v['through']!==f.through ||
      !coverageList(v['repositories']) || !Array.isArray(v['days'])) return false;
  return v['days'].length===1+(Date.parse(f.through)-Date.parse(f.from))/DAY &&
    v['days'].every((d,i)=>object(d) && d['day']===utc(Date.parse(f.from)+i*DAY) &&
      ['commits','pullRequestsOpened','pullRequestsMerged'].every(k=>count(d[k])));
}
export function edge(v:unknown):v is Edge {
  if (!object(v) || !repositoryName(v['repository']) || !login(v['contributor']) || typeof v['bot']!=='boolean' ||
      !count(v['commits']) || !count(v['pullRequests'])) return false;
  if (typeof v['repositoryNode'] !== 'string' || typeof v['contributorNode'] !== 'string') return false;
  const repo = /^github:repo:(\d+)$/.exec(v['repositoryNode']);
  const person = /^github:contributor:(\d+)$/.exec(v['contributorNode']);
  return !!repo && !!person && v['edgeId']==='github:edge:'+repo[1]+':'+person[1];
}
export function cohort(v:unknown):v is Cohort {
  return object(v) && repositoryName(v['fullName']) &&
    ['open','merged','closed','mergedUnderOneDay','mergedOneToThreeDays','mergedThreeToSevenDays','mergedAtLeastSevenDays'].every(k=>count(v[k])) &&
    ['oldestOpenHours','medianOpenHours','medianMergeHours','p95MergeHours'].every(k=>hours(v[k]));
}
export function operations(v:unknown):v is Operations {
  return object(v) && Object.keys(v).length===2 && count(v['eligibleRepositories']) && nullableInstant(v['lastSuccess']);
}
export function hit(v:unknown, repo:string, q:string):v is Hit {
  if (!object(v) || v['fullName']!==repo || !repositoryName(repo) || !instant(v['occurredAt']) ||
      typeof v['reference']!=='string') return false;
  const ref=v['reference'], base='https://github.com/'+repo;
  return (v['type']==='commit' && /^[0-9a-f]{1,64}$/.test(ref) && ref.startsWith(q.toLowerCase()) && v['url']===base+'/commit/'+ref) ||
    (v['type']==='pull-request' && /^[1-9]\d*$/.test(ref) && ref===q && v['url']===base+'/pull/'+ref);
}
export function snapshotDays(repos:RepositorySnapshot[], f:Filters, start:string, end:string):ActivityDay[] {
  if (!repos.length || f.contributor || f.excludeBots || filterError(f)) return [];
  const rows=new Map<string,ActivityDay>();
  for(let t=Date.parse(f.from>start?f.from:start);t<=Date.parse(f.through<end?f.through:end);t+=DAY) {
    const day=utc(t);
    rows.set(day,{day,commits:0,pullRequestsOpened:0,pullRequestsMerged:0});
  }
  for(const repo of repos) for(const d of repo.days) {
    const row=rows.get(d.date);
    if(row){row.commits+=d.commits;row.pullRequestsOpened+=d.opened;row.pullRequestsMerged+=d.merged;}
  }
  return [...rows.values()];
}
