export const MAX_SNAPSHOT_BYTES = 512 * 1024;
export const MAX_LIFETIME_MS = 30 * 60 * 1000;

export interface Totals {
  commits: number; pullRequests: number; openPullRequests: number; contributors: number;
  commitContributors: number; pullContributors: number; mergedPullRequests: number;
  firstCommit: string | null; lastCommit: string | null; firstPull: string | null; lastPull: string | null;
  averageCycleHours: number | null; medianCycleHours: number | null; p95CycleHours: number | null;
}
export interface Day { date: string; commits: number; opened: number; merged: number }
export interface RepositorySnapshot {
  fullName: string; url: string; lastSuccessfulSyncAt: string; totals: Totals; days: Day[];
}
export interface Snapshot {
  schemaVersion: 1; id: string; source: 'GitHub'; generatedAt: string; expiresAt: string;
  coverageStart: string; repositories: RepositorySnapshot[];
}
export interface PublishedManifest {
  schemaVersion: 1; state: 'published'; id: string; generatedAt: string; expiresAt: string; sha256: string;
}
export interface WithdrawnManifest { schemaVersion: 1; state: 'withdrawn' }
export type Manifest = PublishedManifest | WithdrawnManifest;

const idPattern = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;
const datePattern = /^\d{4}-\d\d-\d\d$/;
const namePattern = /^[a-z0-9][a-z0-9-]{0,38}\/(?!\.{1,2}$)[a-z0-9._-]{1,100}$/;
const countKeys = ['commits', 'pullRequests', 'openPullRequests', 'contributors',
  'commitContributors', 'pullContributors', 'mergedPullRequests'];
const cycleKeys = ['averageCycleHours', 'medianCycleHours', 'p95CycleHours'];
const boundaryKeys = ['firstCommit', 'lastCommit', 'firstPull', 'lastPull'];

function object(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}
function fields(value: Record<string, unknown>, names: string[]): boolean {
  return Object.keys(value).length === names.length && names.every(name => Object.hasOwn(value, name));
}
function count(value: unknown): boolean {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0;
}
function instant(value: unknown): value is string {
  return typeof value === 'string' && /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?(?:Z|[+-]\d\d:\d\d)$/.test(value) &&
    Number.isFinite(Date.parse(value));
}
function date(value: unknown): value is string {
  return typeof value === 'string' && datePattern.test(value) && Number.isFinite(Date.parse(value)) &&
    new Date(value).toISOString().slice(0, 10) === value;
}
function validWindow(start: unknown, end: unknown, now: number): boolean {
  if (!instant(start) || !instant(end)) return false;
  const generated = Date.parse(start), expires = Date.parse(end);
  return generated <= now + 30_000 && expires > Math.max(generated, now) && expires - generated <= MAX_LIFETIME_MS;
}

export function validManifest(value: unknown, now = Date.now()): value is Manifest {
  if (!object(value) || value['schemaVersion'] !== 1) return false;
  if (value['state'] === 'withdrawn') return fields(value, ['schemaVersion', 'state']);
  return fields(value, ['schemaVersion', 'state', 'id', 'generatedAt', 'expiresAt', 'sha256']) &&
    value['state'] === 'published' && typeof value['id'] === 'string' && idPattern.test(value['id']) &&
    typeof value['sha256'] === 'string' && /^[0-9a-f]{64}$/.test(value['sha256']) &&
    validWindow(value['generatedAt'], value['expiresAt'], now);
}

export function validSnapshot(value: unknown, now = Date.now()): value is Snapshot {
  if (!object(value) || !fields(value, ['schemaVersion', 'id', 'source', 'generatedAt', 'expiresAt',
    'coverageStart', 'repositories']) || value['schemaVersion'] !== 1 || value['source'] !== 'GitHub' ||
    typeof value['id'] !== 'string' || !idPattern.test(value['id']) ||
    !validWindow(value['generatedAt'], value['expiresAt'], now) || !date(value['coverageStart']) ||
    !Array.isArray(value['repositories']) || value['repositories'].length > 12) return false;
  const names = new Set<string>();
  const coverage = value['coverageStart'];
  return value['repositories'].every(repo => {
    if (!object(repo) || !fields(repo, ['fullName', 'url', 'lastSuccessfulSyncAt', 'totals', 'days']) ||
      typeof repo['fullName'] !== 'string' || !namePattern.test(repo['fullName']) || names.has(repo['fullName']) ||
      repo['url'] !== 'https://github.com/' + repo['fullName'] || !instant(repo['lastSuccessfulSyncAt']) ||
      Date.parse(repo['lastSuccessfulSyncAt']) > Date.parse(value['generatedAt'] as string) ||
      !Array.isArray(repo['days']) || repo['days'].length > 366) return false;
    names.add(repo['fullName']);
    const totals = repo['totals'];
    if (!object(totals) || !fields(totals, [...countKeys, ...cycleKeys, ...boundaryKeys]) ||
      !countKeys.every(key => count(totals[key])) ||
      !cycleKeys.every(key => totals[key] === null || (typeof totals[key] === 'number' &&
        Number.isFinite(totals[key]) && totals[key] >= 0)) ||
      !boundaryKeys.every(key => totals[key] === null || instant(totals[key]))) return false;
    let prior = '';
    return repo['days'].every(day => {
      if (!object(day) || !fields(day, ['date', 'commits', 'opened', 'merged']) || !date(day['date']) ||
        day['date'] < coverage || day['date'] <= prior || !['commits', 'opened', 'merged'].every(key => count(day[key]))) return false;
      prior = day['date'];
      return true;
    });
  });
}

export function matchesManifest(manifest: PublishedManifest, snapshot: Snapshot, digest: string): boolean {
  return manifest.sha256 === digest && manifest.id === snapshot.id &&
    manifest.generatedAt === snapshot.generatedAt && manifest.expiresAt === snapshot.expiresAt;
}
