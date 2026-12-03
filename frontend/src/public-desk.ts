import { Component, computed, DestroyRef, inject, signal } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { Heatmap, Timeline } from './charts';
import { SnapshotDelivery } from './snapshot-delivery';

@Component({
  imports: [RouterLink, Heatmap, Timeline],
  template: `
    <section class="surface public-overview">
      <h1>{{title()}}</h1>
      @if (delivery.current(); as data) {
        <p role="status" data-freshness>{{ data.source === 'live' ? 'Live API response' : 'Published snapshot' }} ·
          Generated {{data.snapshot.generatedAt}} · Valid until {{data.snapshot.expiresAt}}</p>
        <p>GitHub activity in UTC. Snapshot window begins {{data.snapshot.coverageStart}}.</p>
      } @else {
        <div class="publication-state" role="status" data-freshness>
          @if (delivery.unavailable()) {
            <strong>No eligible data is available.</strong><p>{{delivery.publicationNote()}}</p>
          } @else { <p>Checking for a published snapshot…</p> }
        </div>
      }
      @if (delivery.config()?.publicApiOrigin) {
        <button type="button" (click)="delivery.refresh()" [disabled]="delivery.refreshing()">
          {{delivery.refreshing() ? 'Refreshing live data…' : 'Refresh live data'}}
        </button>
      }
      @if (delivery.config()?.operatorOrigin) {
        <a [href]="delivery.config()!.operatorOrigin + '/operator'">Operator workspace</a>
      }
    </section>
    @if (delivery.current(); as data) {
      @if (screen() === 'search') {
        <section class="surface public-overview">
          <p>Search requires the live API. Use a commit SHA prefix or an exact pull request number.</p>
          <form (submit)="lookup($event)">
            <label>Repository <select name="repository">
              @for (repo of data.snapshot.repositories; track repo.fullName) {
                <option [value]="repo.fullName" [selected]="repo.fullName === selection()">{{repo.fullName}}</option>
              }
            </select></label>
            <label>Reference <input name="q" type="text" maxlength="64" pattern="[0-9a-fA-F]+" required></label>
            <button type="submit">Search live</button>
          </form>
          @if (notice()) { <p role="status">{{notice()}}</p> }
          <ul>@for (hit of eligibleHits(); track hit.url) { <li><a [href]="hit.url">{{hit.type}} {{hit.reference}}</a></li> }</ul>
        </section>
      } @else {
        <section class="surface public-overview">
          <form (submit)="filter($event)">
            @if (screen() !== 'detail') {
              <label>Repository <select name="repository">
                <option value="">All approved repositories</option>
                @for (repo of data.snapshot.repositories; track repo.fullName) {
                  <option [value]="repo.fullName" [selected]="repo.fullName === selection()">{{repo.fullName}}</option>
                }
              </select></label>
            }
            <label>From <input name="from" type="date" [value]="from()"></label>
            <label>Through <input name="to" type="date" [value]="to()"></label>
            <button type="submit">Apply filters</button>
          </form>
          @if (!repositories().length) { <p>This repository is outside the current publication.</p> }
          @if (repositories().length && ['overview', 'detail', 'commits', 'pulls'].includes(screen())) {
            <p data-activity>{{periodTotals().commits}} commits · {{periodTotals().opened}} PRs opened · {{periodTotals().merged}} PRs merged in the selected dates</p>
            @if (screen() !== 'pulls') {
              <dd-timeline [series]="commitTimeline()" label="Commits by day" [from]="from()" />
              <dd-heatmap [series]="heatmap()" [from]="from()" [to]="to()" />
            } @else {
              <dd-timeline [series]="mergeTimeline()" label="Merged pull requests by day" [from]="from()" />
            }
          }
        </section>
        @for (repo of repositories(); track repo.fullName) {
          <section class="surface public-overview">
            <h2><a [routerLink]="['/repositories', repo.fullName.replace('/', '~')]" [queryParams]="{ from: from(), to: to() }">{{repo.fullName}}</a></h2>
            <a [href]="repo.url">View on GitHub</a>
            <p>Last successful sync {{repo.lastSuccessfulSyncAt}}.</p>
            <p>Observed commit coverage {{repo.totals.firstCommit ?? 'Unavailable'}} through {{repo.totals.lastCommit ?? 'Unavailable'}}.</p>
            <p>Observed PR coverage {{repo.totals.firstPull ?? 'Unavailable'}} through {{repo.totals.lastPull ?? 'Unavailable'}}.</p>
            @if (screen() === 'contributors' || screen() === 'detail') {
              <p>{{repo.totals.contributors}} distinct identified contributors in the full snapshot window.
                {{repo.totals.commitContributors}} credited on commits and {{repo.totals.pullContributors}} on PRs.</p>
            }
            @if (screen() === 'pulls' || screen() === 'detail') {
              <p>Full snapshot window merge time: median {{repo.totals.medianCycleHours ?? 'Unavailable'}} h,
                p95 {{repo.totals.p95CycleHours ?? 'Unavailable'}} h.</p>
            }
          </section>
        }
        @if (screen() === 'system') {
          <p>Source status above reflects the delivery response. Server and sync diagnostics are available in the operator workspace.</p>
        }
      }
    }
  `,
  styles: [`
    .public-overview { padding: 1rem; margin-bottom: 1rem; overflow-wrap: anywhere; }
    .publication-state { border-inline-start: 2px solid var(--color-amber); margin-block: 1.25rem; padding-inline: 1rem; }
    .publication-state p { color: var(--color-muted); }
    form { display: flex; flex-wrap: wrap; gap: .75rem; align-items: end; }
    label { display: grid; gap: .25rem; } a { margin-inline-start: .4rem; }
  `],
})
export class PublicDesk {
  readonly delivery = inject(SnapshotDelivery);
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  private readonly query = toSignal(this.route.queryParamMap, { initialValue: this.route.snapshot.queryParamMap });
  private readonly path = toSignal(this.route.paramMap, { initialValue: this.route.snapshot.paramMap });
  private readonly data = toSignal(this.route.data, { initialValue: this.route.snapshot.data });
  readonly screen = computed<string>(() => this.data()['screen']);
  readonly title = computed(() => ({ overview: 'Engineering overview', repositories: 'Repositories', detail: 'Repository detail',
    commits: 'Commits', pulls: 'Pull requests', contributors: 'Contributors', search: 'Search activity', system: 'Delivery status'
  } as Record<string, string>)[this.screen()]);
  readonly selection = computed(() => this.path().get('id')?.replace('~', '/') ?? this.query().get('repository') ?? '');
  readonly from = computed(() => this.query().get('from') ?? '');
  readonly to = computed(() => this.query().get('to') ?? '');
  readonly repositories = computed(() => (this.delivery.current()?.snapshot.repositories ?? [])
    .filter(repo => !this.selection() || repo.fullName === this.selection()));
  readonly days = computed(() => {
    const days = new Map<string, { date: string; commits: number; opened: number; merged: number }>();
    for (const repo of this.repositories()) for (const row of repo.days) {
      if ((this.from() && row.date < this.from()) || (this.to() && row.date > this.to())) continue;
      const total = days.get(row.date) ?? { date: row.date, commits: 0, opened: 0, merged: 0 };
      total.commits += row.commits; total.opened += row.opened; total.merged += row.merged;
      days.set(row.date, total);
    }
    return [...days.values()].sort((a, b) => a.date.localeCompare(b.date));
  });
  readonly periodTotals = computed(() => this.days().reduce((total, row) => ({ commits: total.commits + row.commits,
    opened: total.opened + row.opened, merged: total.merged + row.merged }), { commits: 0, opened: 0, merged: 0 }));
  readonly commitTimeline = computed(() => this.days().map(row => ({ date: row.date, value: row.commits })));
  readonly mergeTimeline = computed(() => this.days().map(row => ({ date: row.date, value: row.merged })));
  readonly heatmap = computed(() => this.days().map(row => ({ date: row.date, commits: row.commits })));
  readonly notice = signal('');
  readonly hits = signal<{ type: string; reference: string; url: string }[]>([]);
  private readonly searchRepository = signal('');
  readonly eligibleHits = computed(() => this.delivery.current()?.snapshot.repositories
    .some(repo => repo.fullName === this.searchRepository()) ? this.hits() : []);
  private search?: AbortController;

  constructor() {
    this.delivery.start();
    inject(DestroyRef).onDestroy(() => this.search?.abort());
  }

  filter(event: Event) {
    event.preventDefault();
    const fields = new FormData(event.target as HTMLFormElement);
    void this.router.navigate([], { relativeTo: this.route, queryParams: {
      repository: fields.get('repository') || null, from: fields.get('from') || null, to: fields.get('to') || null,
    } });
  }

  async lookup(event: Event) {
    event.preventDefault();
    this.search?.abort();
    this.hits.set([]);
    const config = this.delivery.config();
    const fields = new FormData(event.target as HTMLFormElement);
    const repo = String(fields.get('repository') ?? ''), q = String(fields.get('q') ?? '');
    if (!config || !/^[0-9a-fA-F]{1,64}$/.test(q)) {
      this.notice.set('Live search is unavailable or the reference is invalid.');
      return;
    }
    const request = new AbortController();
    this.search = request;
    this.searchRepository.set(repo);
    this.notice.set('Searching live…');
    try {
      const params = new URLSearchParams({ repository: repo, q, size: '25' });
      const response = await fetch(config.publicApiOrigin + '/api/public/search?' + params,
        { signal: AbortSignal.any([request.signal, AbortSignal.timeout(2500)]), credentials: 'omit', redirect: 'error' });
      if (!response.ok) throw new Error('Search unavailable.');
      const values = await response.json();
      if (!Array.isArray(values)) throw new Error('Invalid response.');
      if (request.signal.aborted || !this.delivery.current()?.snapshot.repositories.some(item => item.fullName === repo)) return;
      this.hits.set(values.filter(hit => hit && typeof hit.reference === 'string' &&
        ((hit.type === 'commit' && /^[0-9a-f]+$/.test(hit.reference) && hit.url === 'https://github.com/' + repo + '/commit/' + hit.reference) ||
          (hit.type === 'pull-request' && /^\d+$/.test(hit.reference) && hit.url === 'https://github.com/' + repo + '/pull/' + hit.reference))));
      this.notice.set(this.hits().length ? '' : 'No public matches.');
    } catch {
      if (!request.signal.aborted) this.notice.set('Live search is unavailable. Snapshot analytics remain available while eligible.');
    }
  }
}
