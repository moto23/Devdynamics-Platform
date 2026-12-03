import { HttpClient, HttpErrorResponse, HttpParams } from '@angular/common/http';
import { Component, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { firstValueFrom } from 'rxjs';
import { Page, Repository, Run } from './api';

interface Session { enabled: boolean; authenticated: boolean; csrfHeader: string; csrfToken: string }
interface Policy {
  startDate: string | null; lookbackDays: number; requestBudget: number; pageBudget: number;
  recordBudget: number; executionSeconds: number;
}
interface Status {
  publicationApproved: boolean; publicVerifiedAt: string | null; privateRepository: boolean | null;
  uniqueCommits: number; uniquePullRequests: number; schedulingEnabled: boolean;
  lastSuccessfulSyncAt: string | null; nextEligibleSyncAt: string | null;
}
interface Progress extends Run {
  requestsAttempted: number; pagesCommitted: number; retries: number; failures: number;
  commitsWindowStartUtc: string | null; pullsWindowStartUtc: string | null; windowEndUtc: string | null;
  commitsCompletedAtUtc: string | null; pullsCompletedAtUtc: string | null;
}

@Component({
  imports: [FormsModule],
  template: `
    <section class="panel operator-panel" aria-labelledby="operator-title">
      <h1 id="operator-title">Repository administration</h1>
      @if (error()) { <p role="alert">{{error()}}</p> }
      @if (!session()) { <p>Checking session…</p> }
      @else if (!session()?.enabled) { <p>Operator sign-in is disabled on this origin.</p> }
      @else if (!session()?.authenticated) {
        <form ngNoForm (submit)="signIn($event)">
          <label>Username <input name="username" autocomplete="username" value="operator" required></label>
          <label>Password <input name="password" type="password" autocomplete="current-password" required></label>
          <button type="submit" [disabled]="busy()">Sign in</button>
        </form>
      } @else {
        <button type="button" (click)="signOut()" [disabled]="busy()">Sign out</button>
        <form (ngSubmit)="register()">
          <label>GitHub repository <input name="repository" [(ngModel)]="newRepository" placeholder="owner/name" required></label>
          <button type="submit" [disabled]="busy()">Verify and register</button>
        </form>
        <section aria-label="Registered repositories">
          <label>Repository
            <select [ngModel]="selected()?.id" (ngModelChange)="choose($event)" [disabled]="busy()">
              <option [ngValue]="undefined" disabled>Select a repository</option>
              @for (repository of repositories().items; track repository.id) {
                <option [ngValue]="repository.id">{{repository.fullName}}{{repository.active ? '' : ' (inactive)'}}</option>
              }
            </select>
          </label>
          <button type="button" (click)="movePage(-1)"
            [disabled]="busy() || !repositories().page">Previous</button>
          <button type="button" (click)="movePage(1)"
            [disabled]="busy() || !repositories().hasNext">Next</button>
        </section>
        @if (selected(); as repository) {
          <h2>{{repository.fullName}}</h2>
          <form (ngSubmit)="saveSettings(repository)">
            <label>Nickname <input name="nickname" [(ngModel)]="repository.nickname" maxlength="120"></label>
            <label>Notes <textarea name="notes" [(ngModel)]="repository.notes" maxlength="1000"></textarea></label>
            <label><input name="pinned" type="checkbox" [(ngModel)]="repository.pinned">Pinned</label>
            <label>Sync interval in minutes <input name="interval" type="number" min="5" max="10080"
              [(ngModel)]="repository.syncIntervalMinutes"></label>
            <button type="submit" [disabled]="busy()">Save repository</button>
          </form>
          <button type="button" (click)="activate(repository)" [disabled]="busy()">
            {{repository.active ? 'Deactivate' : 'Activate'}}</button>
          @if (!repository.active) {
            <form (ngSubmit)="remove(repository)">
              <label>Type {{repository.fullName}} to remove the repository and its stored activity
                <input name="confirm" [(ngModel)]="confirmation"></label>
              <button type="submit" [disabled]="busy() || confirmation !== repository.fullName">Remove permanently</button>
            </form>
          }
          @if (policy(); as settings) {
            <h3>Backfill policy</h3>
            <form (ngSubmit)="savePolicy(repository.id, settings)">
              <label>Start timestamp <input name="start" [(ngModel)]="settings.startDate" placeholder="2026-11-23T00:00:00Z"></label>
              <label>Lookback days <input name="lookback" type="number" min="1" max="3650" [(ngModel)]="settings.lookbackDays" required></label>
              <label>Requests <input name="requests" type="number" min="3" max="100" [(ngModel)]="settings.requestBudget" required></label>
              <label>Pages <input name="pages" type="number" min="1" max="100" [(ngModel)]="settings.pageBudget" required></label>
              <label>Records <input name="records" type="number" min="1" max="10000" [(ngModel)]="settings.recordBudget" required></label>
              <label>Seconds <input name="seconds" type="number" min="30" max="1800" [(ngModel)]="settings.executionSeconds" required></label>
              <button type="submit" [disabled]="busy()">Save backfill policy</button>
            </form>
          }
          @if (status(); as state) {
            <h3>Publication and scheduling</h3>
            <p>GitHub visibility: {{state.privateRepository === null ? 'Unverified' : state.privateRepository ? 'Private' : 'Public'}}.
              Public verification: {{state.publicVerifiedAt ?? 'None'}}.</p>
            <button type="button" [disabled]="busy() || (!state.publicationApproved && (!repository.active || state.privateRepository !== false))"
              (click)="publish(repository.id, !state.publicationApproved)">
              {{state.publicationApproved ? 'Revoke publication' : 'Approve publication'}}
            </button>
            <p>Stored commits: {{state.uniqueCommits}}. Stored pull requests: {{state.uniquePullRequests}}.</p>
            <p>Scheduled sync {{state.schedulingEnabled ? 'enabled while the backend is running' : 'disabled'}}.
              Last successful sync: {{state.lastSuccessfulSyncAt ?? 'None'}}.
              Next eligible sync: {{state.nextEligibleSyncAt ?? 'None'}}.</p>
          }
          <h3>Synchronization</h3>
          <button type="button" (click)="sync(repository.id, '')" [disabled]="busy() || !repository.active">Start sync</button>
          <button type="button" (click)="sync(repository.id, '/backfill')" [disabled]="busy() || !repository.active">Start backfill</button>
          <button type="button" (click)="sync(repository.id, '/pause')" [disabled]="busy() || !run() || !!run()?.completedAtUtc || run()?.status === 'PAUSED'">Pause</button>
          <button type="button" (click)="sync(repository.id, '/resume')" [disabled]="busy() || run()?.status !== 'PAUSED'">Resume</button>
          <button type="button" (click)="refresh(repository.id)" [disabled]="busy()">Refresh status</button>
          @if (run(); as progress) {
            <p>{{progress.status}} · {{progress.phase}}. {{progress.requestsAttempted}} requests,
              {{progress.pagesCommitted}} committed pages, {{progress.retries}} retries, {{progress.failures}} failures.</p>
            <p>Commit checkpoint: {{progress.commitsCompletedAtUtc ?? 'Incomplete'}}.
              PR checkpoint: {{progress.pullsCompletedAtUtc ?? 'Incomplete'}}.</p>
            @if (progress.retryAtUtc) { <p>Retry eligible at {{progress.retryAtUtc}}</p> }
            @if (progress.error) { <p role="status">{{progress.error}}</p> }
          }
        }
      }
    </section>
  `,
  styles: [`
    .operator-panel { padding: 1rem; }
    form, section[aria-label] { display: flex; flex-wrap: wrap; gap: .75rem; align-items: end; margin-block: 1rem; }
    label { display: grid; gap: .25rem; }
    button { margin-inline-end: .25rem; }
  `],
})
export class Operator {
  private readonly http = inject(HttpClient);
  readonly session = signal<Session | null>(null);
  readonly repositories = signal<Page<Repository>>({ items: [], page: 0, size: 25, hasNext: false });
  readonly selected = signal<Repository | null>(null);
  readonly policy = signal<Policy | null>(null);
  readonly status = signal<Status | null>(null);
  readonly run = signal<Progress | null>(null);
  readonly error = signal('');
  readonly busy = signal(false);
  newRepository = '';
  confirmation = '';

  constructor() { void this.act(() => this.loadSession()); }

  async act(action: () => Promise<void>) {
    if (this.busy()) return;
    this.busy.set(true);
    this.error.set('');
    try { await action(); }
    catch (failure) {
      if (failure instanceof HttpErrorResponse && failure.status === 401) {
        await this.loadSession().catch(() => this.session.set(null));
      }
      const message = failure instanceof HttpErrorResponse ? failure.error?.detail : null;
      this.error.set(typeof message === 'string' ? message : 'The request could not be completed.');
    } finally { this.busy.set(false); }
  }

  signIn(event: SubmitEvent) {
    event.preventDefault();
    const form = event.target as HTMLFormElement;
    const fields = new FormData(form);
    const body = new HttpParams().set('username', String(fields.get('username') ?? ''))
      .set('password', String(fields.get('password') ?? ''));
    form.reset();
    void this.act(async () => {
      await this.write('POST', '/operator/login', body);
      await this.loadSession();
    });
  }

  signOut() {
    void this.act(async () => {
      await this.write('POST', '/operator/logout');
      await this.loadSession();
    });
  }

  movePage(delta: number) {
    void this.act(() => this.loadRepositories(this.repositories().page + delta));
  }

  refresh(id: number) {
    void this.act(() => this.loadDetails(id));
  }

  async loadSession() {
    const session = await firstValueFrom(this.http.get<Session>('/operator/session'));
    this.session.set(session);
    if (session.authenticated) await this.loadRepositories(0);
    else {
      this.clearSelection();
      this.repositories.set({ items: [], page: 0, size: 25, hasNext: false });
    }
  }

  async loadRepositories(page: number) {
    this.clearSelection();
    this.repositories.set(await firstValueFrom(this.http.get<Page<Repository>>('/operator/api/repositories',
      { params: { page, size: 25, includeInactive: true, githubOnly: true } })));
  }

  choose(id: number) {
    void this.act(async () => {
      this.clearSelection();
      this.selected.set(this.repositories().items.find(item => item.id === id) ?? null);
      if (this.selected()) await this.loadDetails(id);
    });
  }

  register() {
    void this.act(async () => {
      const saved = await this.write<Repository>('POST', '/operator/api/repositories', { fullName: this.newRepository.trim() });
      this.newRepository = '';
      await this.loadRepositories(this.repositories().page);
      this.selected.set(saved);
      await this.loadDetails(saved.id);
    });
  }

  saveSettings(repository: Repository) {
    void this.act(async () => {
      const saved = await this.write<Repository>('PUT', this.repo(repository.id), { nickname: repository.nickname,
        notes: repository.notes, pinned: !!repository.pinned, syncIntervalMinutes: repository.syncIntervalMinutes ?? null });
      this.replace(saved);
      await this.loadDetails(saved.id);
    });
  }

  activate(repository: Repository) {
    void this.act(async () => {
      const saved = await this.write<Repository>('PATCH', this.repo(repository.id) + '/activation', { active: !repository.active });
      this.replace(saved);
      await this.loadDetails(saved.id);
    });
  }

  remove(repository: Repository) {
    if (this.confirmation !== repository.fullName) return;
    void this.act(async () => {
      await this.write('DELETE', this.repo(repository.id), undefined, { 'X-Confirm-Repository': this.confirmation });
      await this.loadRepositories(this.repositories().page);
    });
  }

  savePolicy(id: number, policy: Policy) {
    void this.act(async () => {
      this.policy.set(await this.write<Policy>('PUT', this.repo(id) + '/sync/policy',
        { ...policy, startDate: policy.startDate?.trim() || null }));
    });
  }

  publish(id: number, approved: boolean) {
    void this.act(async () => {
      await this.write('PUT', this.repo(id) + '/sync/publication', { approved });
      await this.loadDetails(id);
    });
  }

  sync(id: number, action: string) {
    void this.act(async () => {
      await this.write('POST', this.repo(id) + '/sync' + action);
      await this.loadDetails(id);
    });
  }

  async loadDetails(id: number) {
    const path = this.repo(id) + '/sync';
    const [policy, status, run] = await Promise.all([
      firstValueFrom(this.http.get<Policy>(path + '/policy')),
      firstValueFrom(this.http.get<Status>(path + '/status')),
      firstValueFrom(this.http.get<Progress>(path)).catch(failure => {
        if (failure instanceof HttpErrorResponse && failure.status === 404) return null;
        throw failure;
      }),
    ]);
    this.policy.set(policy);
    this.status.set(status);
    this.run.set(run);
  }

  private replace(repository: Repository) {
    this.selected.set(repository);
    this.repositories.update(page => ({ ...page, items: page.items.map(item => item.id === repository.id ? repository : item) }));
  }

  private clearSelection() {
    this.selected.set(null);
    this.policy.set(null);
    this.status.set(null);
    this.run.set(null);
    this.confirmation = '';
  }

  private repo(id: number) { return '/operator/api/repositories/' + id; }

  private write<T>(method: string, path: string, body?: unknown, headers: Record<string, string> = {}) {
    const session = this.session();
    if (!session?.csrfToken) throw new Error('Session token unavailable.');
    return firstValueFrom(this.http.request<T>(method, path,
      { body, headers: { ...headers, [session.csrfHeader]: session.csrfToken } }));
  }
}
