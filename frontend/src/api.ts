import { HttpClient, HttpParams } from '@angular/common/http';
import { Injectable, inject, signal } from '@angular/core';
import { map } from 'rxjs';

export interface Summary {
  totalCommits: number; totalPullRequests: number; mergedPullRequests: number; openPullRequests: number;
  contributorCount: number; repositoryCount: number; avgPrCycleHours: number; medianPrCycleHours: number; p95PrCycleHours: number;
}
export interface CommitTrend { date: string; commits: number }
export interface PrCycle { date: string; avgHours: number; mergedCount: number }
export interface Repository {
  id: number; fullName: string; nickname: string | null; provider: string; active: boolean;
  notes?: string | null; pinned?: boolean; syncIntervalMinutes?: number | null;
}
export interface UserStats {
  login: string; name: string | null; isBot: boolean; commits: number; pullRequestsOpened: number;
  pullRequestsMerged: number; repositoryCount: number; score: number; lastActivityUtc: string | null;
}
export interface Commit {
  sha: string; message: string; committedAt: string; authorName: string;
  contributor: { login: string } | null; repository: { fullName: string };
}
export interface Pull {
  number: number; title: string; state: string; createdAt: string; updatedAt: string;
  mergedAt: string | null; authorLogin: string | null; repository: { fullName: string };
}
export interface Run {
  status: string; phase: string; queuedAtUtc: string; completedAtUtc: string | null;
  commitsIngested: number; pullRequestsIngested: number; error: string | null; retryAtUtc: string | null;
}
export interface SearchRow {
  rowId: number; repositoryId: number; repository: string; contributor: string | null;
  type: 'commit' | 'pull-request'; reference: string; title: string; occurredAt: string;
}
export interface Page<T> { items: T[]; page: number; size: number; hasNext: boolean }
export interface Connection<T> {
  items: T[]; pageInfo: { hasNextPage: boolean; hasPreviousPage: boolean; endCursor: string | null; totalCount: number | null };
}
export interface SearchPage extends Page<SearchRow> { engine: 'postgresql' | 'elasticsearch' }
export interface SystemStatus { api: string; database: string; elasticsearchConfigured: boolean }
export type Params = Record<string, string | number | boolean | null | undefined>;

@Injectable({ providedIn: 'root' })
export class Api {
  private readonly http = inject(HttpClient);
  readonly operator = signal(false);

  constructor() {
    this.http.get<{ operator?: boolean }>('/workspace.json').subscribe({
      next: (value) => this.operator.set(value.operator === true),
      error: () => this.operator.set(false),
    });
  }

  get<T>(demo: boolean, path: string, fields: Params = {}) {
    let params = new HttpParams();
    for (const [name, value] of Object.entries(fields)) {
      if (value !== null && value !== undefined && value !== '') params = params.set(name, value);
    }
    return this.http.get<T>(`/api/${demo ? 'demo' : 'v1'}/${path}`, { params });
  }

  repositories(demo: boolean, page = 0, size = 8, search = '', includeInactive = false) {
    if (!demo) return this.get<Page<Repository>>(false, 'repositories', { page, size, search, includeInactive, githubOnly: true });
    return this.get<Repository[]>(true, 'repositories').pipe(map((rows) => {
      const filtered = rows.filter(row => `${row.fullName} ${row.nickname ?? ''}`.toLowerCase().includes(search.toLowerCase()));
      return { items: filtered.slice(page * size, (page + 1) * size), page, size, hasNext: filtered.length > (page + 1) * size };
    }));
  }

  save<T>(method: 'POST' | 'PUT' | 'PATCH', path: string, body: unknown) {
    return this.http.request<T>(method, '/api/v1/' + path, { body });
  }
}
