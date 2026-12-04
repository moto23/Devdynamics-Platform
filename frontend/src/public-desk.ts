import { Component, computed, inject } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { Heatmap, Timeline } from './charts';
import type { Screen } from './public-intelligence';
import { PublicAnalysis } from './public-analysis';
import { SnapshotDelivery } from './snapshot-delivery';
import { date, DAY } from './intelligence-contract';

@Component({
  imports: [RouterLink, Heatmap, Timeline, PublicAnalysis],
  template: `
    @if (specialized()) { <dd-public-analysis [screen]="specialized()!"/> } @else {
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
          } @else { <p>Checking for eligible GitHub analytics…</p> }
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
        <section class="surface public-overview">
          <form (submit)="filter($event)">
            @if (screen() !== 'detail') {
              <label>Repository <select name="repository">
                <option value="">All approved repositories</option>
                @for (repo of delivery.repositories(); track repo.fullName) {
                  <option [value]="repo.fullName" [selected]="repo.fullName === selection()">{{repo.fullName}}</option>
                }
              </select></label>
            }
            <label>From <input name="from" type="date" [value]="from()"></label>
            <label>Through <input name="to" type="date" [value]="to()"></label>
            <button type="submit">Apply filters</button>
          </form>
          @if (!repositories().length) { <p>This repository is outside the current publication.</p> }
          @if (rangeError()) { <p role="status">{{rangeError()}}</p> }
          @else if (repositories().length) {
            <dl class="public-kpis" data-activity aria-label="Recorded activity in the selected dates">
              <div><dt>Commits</dt><dd>{{periodTotals().commits}}</dd></div>
              <div><dt>PRs opened</dt><dd>{{periodTotals().opened}}</dd></div>
              <div><dt>PRs merged</dt><dd>{{periodTotals().merged}}</dd></div>
            </dl>
            <p>Counts use stored UTC activity within the selected dates. Historical coverage can be incomplete.</p>
            @if (screen() !== 'pulls') {
              <dd-timeline [series]="commitTimeline()" label="Commits by day" [from]="from()" />
              <dd-heatmap [series]="heatmap()" [from]="from()" [to]="to()" />
            } @else {
              <dd-timeline [series]="mergeTimeline()" label="Merged pull requests by day" [from]="from()" />
            }
          }
        </section>
        @if (!rangeError() && comparisons().length > 1) {
          <section class="surface public-overview"><h2>Repository comparison</h2>
            <div class="comparison" tabindex="0" role="region" aria-label="Repository comparison table">
              <table><thead><tr><th scope="col">Repository</th><th scope="col">Commits</th><th scope="col">PRs opened</th><th scope="col">PRs merged</th></tr></thead>
                <tbody>@for (row of comparisons(); track row.fullName) {<tr>
                  <th scope="row"><a [routerLink]="['/repositories', row.fullName.replace('/', '~')]" [queryParams]="{from:from() || null,to:to() || null}">{{row.fullName}}</a></th>
                  <td>{{row.commits}}</td><td>{{row.opened}}</td><td>{{row.merged}}</td>
                </tr>}</tbody>
              </table>
            </div>
          </section>
        }
        @for (repo of repositories(); track repo.fullName) {
          <section class="surface public-overview">
            <h2><a [routerLink]="['/repositories', repo.fullName.replace('/', '~')]" [queryParams]="{ from: from(), to: to() }">{{repo.fullName}}</a></h2>
            <a [href]="repo.url">View on GitHub</a>
            <a routerLink="/commits" [queryParams]="{repository:repo.fullName,from:from() || null,through:to() || null}">Commit activity</a>
            <a routerLink="/pulls" [queryParams]="{repository:repo.fullName,from:from() || null,through:to() || null}">Pull requests</a>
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
    }
    }
  `,
  styles: [`
    .public-overview { padding: 1rem; margin-bottom: 1rem; overflow-wrap: anywhere; }
    .publication-state { border-inline-start: 2px solid var(--color-amber); margin-block: 1.25rem; padding-inline: 1rem; }
    .publication-state p { color: var(--color-muted); }
    form { display: flex; flex-wrap: wrap; gap: .75rem; align-items: end; }
    label { display: grid; gap: .25rem; } a { margin-inline-start: .4rem; }
    .public-kpis { display:grid;grid-template-columns:repeat(auto-fit,minmax(135px,1fr));gap:1rem;margin-block:1.25rem }
    .public-kpis div { border-top:2px solid var(--color-accent);padding-block:.65rem }
    .public-kpis dt { color:var(--color-muted) }
    .public-kpis dd { margin:0;font-size:clamp(1.5rem,4vw,2.6rem);font-variant-numeric:tabular-nums }
    .comparison { overflow:auto }
    .comparison table { width:100%;border-collapse:collapse }
    .comparison th,.comparison td { padding:.55rem;text-align:start;border-bottom:1px solid var(--color-rule) }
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
  readonly specialized = computed(() => ['commits','pulls','contributors','system','repositories','search'].includes(this.screen()) ? this.screen() as Screen : null);
  readonly title = computed(() => ({ overview: 'Engineering overview', repositories: 'Repositories', detail: 'Repository detail',
    commits: 'Commits', pulls: 'Pull requests', contributors: 'Contributors', search: 'Search activity', system: 'Delivery status'
  } as Record<string, string>)[this.screen()]);
  readonly selection = computed(() => this.path().get('id')?.replace('~', '/') ?? this.query().get('repository') ?? '');
  readonly from = computed(() => this.query().get('from') ?? '');
  readonly to = computed(() => this.query().get('through') ?? this.query().get('to') ?? '');
  readonly rangeError = computed(() => {
    const from = this.from(), to = this.to();
    return (from && !date(from)) || (to && !date(to)) || (from && to && (from > to || Date.parse(to)-Date.parse(from) >= 366*DAY))
      ? 'Choose an inclusive UTC range of up to 366 days.' : '';
  });
  readonly repositories = computed(() => this.delivery.repositories()
    .filter(repo => !this.selection() || repo.fullName === this.selection()));
  private within(date: string) {
    return (!this.from() || date >= this.from()) && (!this.to() || date <= this.to());
  }
  readonly comparisons = computed(() => this.repositories().map(repo => ({
    fullName: repo.fullName,
    ...repo.days.filter(row => this.within(row.date)).reduce((sum, row) => ({
      commits: sum.commits + row.commits, opened: sum.opened + row.opened, merged: sum.merged + row.merged,
    }), { commits: 0, opened: 0, merged: 0 }),
  })));
  readonly days = computed(() => {
    const days = new Map<string, { date: string; commits: number; opened: number; merged: number }>();
    for (const repo of this.repositories()) for (const row of repo.days) {
      if (!this.within(row.date)) continue;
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
  constructor() { this.delivery.start(); }

  filter(event: Event) {
    event.preventDefault();
    const fields = new FormData(event.target as HTMLFormElement);
    void this.router.navigate([], { relativeTo: this.route, queryParams: {
      repository: fields.get('repository') || null, from: fields.get('from') || null, to: fields.get('to') || null,
    } });
  }

}
