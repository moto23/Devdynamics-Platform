import { DatePipe, DecimalPipe, NgTemplateOutlet } from '@angular/common';
import { Component, computed, effect, inject, signal } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { catchError, forkJoin, map, Observable, of, switchMap, throwError } from 'rxjs';
import {
  Api, Commit, CommitTrend, Connection, Page, Params, PrCycle, Pull, Repository, Run, SearchPage, Summary, SystemStatus, UserStats,
} from './api';
import { Heatmap, Timeline } from './charts';
import { Icon } from './icon';

interface DeskData {
  summary?: Summary;
  trends?: CommitTrend[];
  cycles?: PrCycle[];
  repositories?: Page<Repository>;
  repoStats?: { repository: Repository; summary: Summary | null }[];
  contributors?: Connection<UserStats>;
  commits?: Connection<Commit>;
  pulls?: Connection<Pull>;
  search?: SearchPage | null;
  health?: SystemStatus;
  repository?: Repository | null;
  run?: Run | null;
}

const titles: Record<string, [string, string]> = {
  overview: ['Engineering overview', 'Track change across repositories, contributions and pull requests.'],
  repositories: ['Repository explorer', 'Inspect activity and synchronization for tracked repositories.'],
  detail: ['Repository detail', 'Review contributions, pull requests and synchronization.'],
  commits: ['Commit analytics', 'Read commit frequency and contribution patterns in UTC.'],
  pulls: ['Pull requests', 'Inspect review throughput and time from open to merge.'],
  contributors: ['Contributors', 'Compare commit activity, pull requests and repository reach.'],
  search: ['Search activity', 'Find commits and pull requests across tracked repositories.'],
  system: ['System health', 'Check application, database and search availability.'],
};

@Component({
  selector: 'dd-desk',
  imports: [DatePipe, DecimalPipe, NgTemplateOutlet, RouterLink, Icon, Timeline, Heatmap],
  templateUrl: './desk.html',
})
export class Desk {
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  readonly api = inject(Api);
  private readonly routeData = toSignal(this.route.data, { initialValue: this.route.snapshot.data });
  private readonly path = toSignal(this.route.paramMap, { initialValue: this.route.snapshot.paramMap });
  readonly query = toSignal(this.route.queryParamMap, { initialValue: this.route.snapshot.queryParamMap });
  readonly refresh = signal(0);
  readonly data = signal<DeskData>({});
  readonly pending = signal(true);
  readonly error = signal('');
  readonly notice = signal('');
  readonly saving = signal(false);
  readonly filterOpen = signal(false);
  readonly screen = computed<string>(() => this.routeData()['screen']);
  readonly demo = computed(() => this.query().get('workspace') !== 'github' || !this.api.operator());
  readonly workspace = computed(() => this.demo() ? {} : { workspace: 'github' });
  readonly heading = computed(() => titles[this.screen()]);
  readonly page = computed(() => Math.max(0, Number(this.query().get('page')) || 0));
  readonly trail = computed(() => (this.query().get('trail') || '').split('~').filter(Boolean));
  readonly trend = computed(() => (this.data().trends ?? []).map(row => ({ date: row.date, value: row.commits })));
  readonly cycle = computed(() => (this.data().cycles ?? []).map(row => ({ date: row.date, value: row.avgHours })));
  readonly metrics = computed(() => {
    const summary = this.data().summary;
    if (!summary) return [];
    return [
      { label: 'Commits', value: summary.totalCommits, suffix: '', detail: 'Default branch', route: '/commits', accent: 'mint' },
      { label: 'Pull requests', value: summary.totalPullRequests, suffix: '', detail: `${summary.mergedPullRequests} merged`, route: '/pulls', accent: 'blue' },
      { label: 'Contributors', value: summary.contributorCount, suffix: '', detail: 'With commits in range', route: '/contributors', accent: '' },
      { label: 'Median merge time', value: this.data().cycles?.length ? summary.medianPrCycleHours : null, suffix: 'h', detail: 'Open to merge', route: '/pulls', accent: 'amber' },
    ];
  });
  readonly recent = computed(() => [
    ...(this.data().commits?.items ?? []).map(row => ({
      key: row.sha, name: row.message, repository: row.repository.fullName, date: row.committedAt, type: 'commit', state: 'Commit',
    })),
    ...(this.data().pulls?.items ?? []).map(row => ({
      key: row.repository.fullName + row.number, name: row.title, repository: row.repository.fullName,
      date: row.updatedAt, type: 'pull-request', state: row.mergedAt ? 'Merged PR' : 'Pull request',
    })),
  ].sort((a, b) => b.date.localeCompare(a.date)).slice(0, 5));

  constructor() {
    effect(cleanup => {
      const screen = this.screen();
      const demo = this.demo();
      const q = this.query();
      const id = Number(this.path().get('id'));
      this.refresh();
      this.pending.set(true);
      this.error.set('');
      const filter: Params = {
        repository: q.get('repository'), contributor: q.get('contributor'),
        startDate: this.asDay(q.get('from')), endDate: this.asDay(q.get('to'), true),
        excludeBots: q.get('bots') === 'false',
      };
      const sub = this.load(screen, demo, filter, id).subscribe({
        next: result => { this.data.set(result); this.pending.set(false); },
        error: error => {
          this.data.set({});
          this.pending.set(false);
          this.error.set(error.status === 400 ? 'These filters could not be applied. Check the date range and try again.'
            : 'The workspace could not be loaded. Check the backend and try again.');
        },
      });
      cleanup(() => sub.unsubscribe());
    });
  }

  text(name: string) { return this.query().get(name) ?? ''; }

  update(values: Params, paging = false) {
    this.notice.set('');
    void this.router.navigate([], { relativeTo: this.route, queryParamsHandling: 'merge',
      queryParams: { ...(paging ? {} : { page: null, trail: null }), ...values } });
  }

  apply(event: Event, extra: Params = {}) {
    event.preventDefault();
    const form = new FormData(event.currentTarget as HTMLFormElement);
    const values: Params = Object.fromEntries([...form].map(([key, value]) => [key, String(value).trim() || null]));
    this.update({ ...values, ...extra });
  }

  reset() {
    this.update({ repository: null, contributor: null, from: null, to: null, q: null, search: null,
      bots: null, sortBy: null, descending: null, state: null, type: null, includeInactive: null });
  }

  paginate(advance: boolean, cursor: string | null = null, offset = false) {
    if (offset) {
      this.update({ page: Math.max(0, this.page() + (advance ? 1 : -1)) }, true);
    } else {
      const next = advance && cursor ? [...this.trail(), cursor] : this.trail().slice(0, -1);
      this.update({ trail: next.join('~') || null }, true);
    }
  }

  drillDay(date: string) { this.update({ from: date, to: date }); }
  reload() { this.refresh.update(count => count + 1); }
  contributorLink(login: string) { return { ...this.workspace(), contributor: login }; }

  repoLink(id: number) { return ['/repositories', id]; }

  action(method: 'POST' | 'PATCH' | 'PUT', path: string, body: unknown, success: string) {
    if (this.demo() || this.saving()) return;
    this.saving.set(true);
    this.notice.set('');
    this.api.save(method, path, body).subscribe({
      next: () => { this.saving.set(false); this.notice.set(success); this.refresh.update(count => count + 1); },
      error: response => {
        this.saving.set(false);
        this.notice.set(response.status === 409 ? 'This change conflicts with the current repository state.'
          : 'The action failed. Check the input or repository status and retry.');
      },
    });
  }

  add(event: Event) {
    event.preventDefault();
    const form = event.currentTarget as HTMLFormElement;
    const name = String(new FormData(form).get('fullName')).trim();
    this.action('POST', 'repositories', { fullName: name }, 'Repository added.');
  }

  edit(event: Event, repository: Repository) {
    event.preventDefault();
    const fields = new FormData(event.currentTarget as HTMLFormElement);
    const interval = String(fields.get('interval') || '');
    this.action('PUT', `repositories/${repository.id}`, {
      nickname: String(fields.get('nickname') || '').trim() || null,
      notes: String(fields.get('notes') || '').trim() || null,
      pinned: fields.has('pinned'), syncIntervalMinutes: interval ? Number(interval) : null,
    }, 'Repository settings saved.');
  }

  engine(engine: string) { return engine === 'elasticsearch' ? 'Elasticsearch' : 'PostgreSQL'; }
  label(state: string) { return state.toLowerCase().replaceAll('_', ' '); }
  prState(item: Pull) { return item.mergedAt ? 'Merged' : item.state === 'open' ? 'Open' : 'Closed'; }
  title(text: string) { return text.split(/\r?\n/)[0]; }

  private asDay(value: string | null, end = false) {
    return value && /^\d{4}-\d{2}-\d{2}$/.test(value) ? value + (end ? 'T23:59:59.999999Z' : 'T00:00:00Z') : null;
  }

  private load(screen: string, demo: boolean, filter: Params, id: number): Observable<DeskData> {
    const after = this.trail().at(-1);
    const analytics = <T>(path: string, fields: Params = filter) => this.api.get<T>(demo, 'analytics/' + path, fields);
    const commitRows = (fields = filter, first = 8) => analytics<Connection<Commit>>('activity', { ...fields, type: 'commits', first, after });
    const pullRows = (fields = filter, first = 8) => analytics<Connection<Pull>>('activity', {
      ...fields, type: 'pull-requests', first, after, state: this.text('state'),
    });
    switch (screen) {
      case 'overview':
        return forkJoin({
          summary: analytics<Summary>('summary'),
          trends: analytics<CommitTrend[]>('commit-trends'),
          cycles: analytics<PrCycle[]>('pr-cycle-time'),
          commits: commitRows(filter, 5), pulls: pullRows(filter, 5),
          repoStats: this.api.repositories(demo, 0, 4).pipe(switchMap(page => {
            const repositories = filter['repository']
              ? page.items.filter(repository => repository.fullName === filter['repository']) : page.items;
            return repositories.length ? forkJoin(repositories.map(repository =>
              analytics<Summary>('summary', { ...filter, repository: repository.fullName }).pipe(
                map(summary => ({ repository, summary })), catchError(() => of({ repository, summary: null }))),
            )) : of([]);
          })),
        });
      case 'repositories':
        return this.api.repositories(demo, this.page(), 8, this.text('search'), this.text('includeInactive') === 'true')
          .pipe(map(repositories => ({ repositories })));
      case 'detail': {
        const selected = demo ? this.api.repositories(true, 0, 100).pipe(map(page => page.items.find(row => row.id === id) ?? null))
          : this.api.get<Repository>(false, 'repositories/' + id).pipe(
            map(repository => repository.provider === 'github' ? repository : null),
            catchError(error => error.status === 404 ? of(null) : throwError(() => error)));
        return selected.pipe(switchMap(repository => {
          if (!repository) return of({ repository });
          const scoped = { ...filter, repository: repository.fullName };
          return forkJoin({
            repository: of(repository), summary: analytics<Summary>('summary', scoped),
            trends: analytics<CommitTrend[]>('commit-trends', scoped),
            cycles: analytics<PrCycle[]>('pr-cycle-time', scoped),
            ...(this.text('tab') === 'pulls' ? { pulls: pullRows(scoped, 6) } : { commits: commitRows(scoped, 6) }),
            run: demo ? of(null) : this.api.get<Run>(false, `repositories/${id}/sync`).pipe(
              catchError(error => error.status === 404 ? of(null) : throwError(() => error))),
          });
        }));
      }
      case 'commits':
        return forkJoin({
          trends: analytics<CommitTrend[]>('commit-trends'), commits: commitRows(),
          repositories: this.api.repositories(demo, 0, 100),
        });
      case 'pulls':
        return forkJoin({
          summary: analytics<Summary>('summary'), cycles: analytics<PrCycle[]>('pr-cycle-time'),
          pulls: pullRows(), repositories: this.api.repositories(demo, 0, 100),
        });
      case 'contributors':
        return forkJoin({
          repositories: this.api.repositories(demo, 0, 100),
          contributors: analytics<Connection<UserStats>>('contributors', {
            ...filter, search: this.text('search'), sortBy: this.text('sortBy') || 'commits',
            descending: this.text('descending') !== 'false', after, first: 8,
          }),
        });
      case 'search':
        return forkJoin({
          repositories: this.api.repositories(demo, 0, 100),
          search: this.api.get<SearchPage>(demo, 'search', {
            q: this.text('q'), repository: this.text('repository'), contributor: this.text('contributor'),
            type: this.text('type'), page: this.page(), size: demo ? 4 : 12,
          }),
        });
      default:
        return forkJoin({
          health: this.api.get<SystemStatus>(true, 'system'),
          search: this.api.get<SearchPage>(demo, 'search', { size: 1 }).pipe(catchError(() => of(null))),
        });
    }
  }
}
