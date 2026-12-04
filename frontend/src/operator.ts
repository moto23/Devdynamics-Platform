import { Component, ElementRef, OnDestroy, ViewChild, input, computed, signal } from '@angular/core';
import { DatePipe } from '@angular/common';
import { FormsModule } from '@angular/forms';
import type { Page, Repository, Run } from './api';

interface Session {
  enabled: boolean; authenticated: boolean; csrfHeader: string; csrfToken: string;
  idleSeconds: number; absoluteExpiresAt: string | null;
}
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
  windowEndUtc: string | null; commitsCompletedAtUtc: string | null; pullsCompletedAtUtc: string | null;
  provisionalObservedAt: string | null; recordsReceived: number;
}
interface Health {
  schedulingEnabled: boolean; publicationExpected: boolean;
  ingestionAndPublication: {depth: number; paused: number; recentFailures: number; lastSuccess: string | null;
    authoritative: string | null; provisional: string | null; outcome: string | null; recordedAt: string | null;
    expiresAt: string | null; overdue: boolean};
  search: {enabled: boolean; available: boolean; current: boolean; revisionLag: number | null};
}
class OperatorError extends Error {
  constructor(readonly status: number, detail: string) { super(detail); }
}
const registry = '/operator/api/repositories';
const emptyPage = (): Page<Repository> => ({items: [], page: 0, size: 25, hasNext: false});
type Confirmation = 'Deactivate' | 'Approve publication' | 'Revoke publication' | 'Remove permanently';
const sections = ['Overview', 'Repositories', 'Ingestion', 'Publication'] as const;

@Component({selector:'dd-instant', imports:[DatePipe], template:`
  @if (value(); as instant) { <time [attr.datetime]="instant">{{instant | date:'dd MMM yyyy':'UTC'}} <span>{{instant | date:'HH:mm:ss':'UTC'}} UTC</span></time> }
  @else { {{fallback()}} }`, styles:['span {white-space:nowrap}']})
export class InstantReading {
  readonly value = input.required<string | null>();
  readonly fallback = input('None recorded');
}

@Component({imports: [FormsModule, InstantReading], templateUrl:'./operator.html', styleUrl:'./operator.css'})
export class Operator implements OnDestroy {
  readonly sections = sections;
  readonly section = signal<typeof sections[number]>('Overview');
  readonly session = signal<Session | null>(null);
  readonly repositories = signal(emptyPage());
  readonly selected = signal<Repository | null>(null);
  readonly status = signal<Status | null>(null);
  readonly run = signal<Progress | null>(null);
  readonly health = signal<Health | null>(null);
  readonly healthError = signal(false);
  readonly error = signal('');
  readonly message = signal('');
  readonly busy = signal(false);
  readonly loaded = signal(false);
  readonly checkedAt = signal('');
  readonly unfinished = computed(() => !!this.run() && !this.run()?.completedAtUtc);
  repoDraft: Repository | null = null;
  policyDraft: Policy | null = null;
  search = '';
  private appliedSearch = '';
  newRepository = '';
  confirmation = '';
  intent: Confirmation | null = null;
  @ViewChild('confirm') dialog?: ElementRef<HTMLDialogElement>;
  private invoker?: HTMLElement;
  private generation = new AbortController();
  private readonly lifetime = new AbortController();
  private expiryTimer?: ReturnType<typeof setTimeout>;
  private deadline = 0;

  constructor() {
    void this.checkSession();
    const options = {signal: this.lifetime.signal};
    window.addEventListener('pagehide', () => this.clear(), options);
    window.addEventListener('pageshow', event => { if (event.persisted) void this.checkSession(); }, options);
    document.addEventListener('visibilitychange', () => {
      if (!document.hidden && this.deadline && Date.now() >= this.deadline) this.lock();
    }, options);
  }

  private clearSelection() {
    this.invoker = undefined;
    this.dialog?.nativeElement.close();
    this.intent = null;
    this.confirmation = '';
    this.selected.set(null);
    this.policyDraft = null;
    this.repoDraft = null;
    this.status.set(null);
    this.run.set(null);
  }

  private clear() {
    this.generation.abort();
    this.generation = new AbortController();
    clearTimeout(this.expiryTimer);
    this.deadline = 0;
    this.clearSelection();
    this.session.set(null);
    this.health.set(null);
    this.healthError.set(false);
    this.repositories.set(emptyPage());
    this.loaded.set(false);
    this.section.set('Overview');
    this.error.set('');
    this.message.set('');
    this.checkedAt.set('');
    this.busy.set(false);
    this.search = this.appliedSearch = this.newRepository = '';
  }

  private lock() {
    this.clear();
    this.error.set('Your session needs verification. Check the session to continue.');
  }

  private arm(session: Session, started: number) {
    const deadline = Math.min(started + session.idleSeconds * 1000, Date.parse(session.absoluteExpiresAt ?? ''));
    if (!Number.isFinite(deadline) || deadline <= Date.now()) {
      this.lock();
      throw new DOMException('Expired','AbortError');
    }
    // Concurrent reads can finish out of order. An earlier deadline is safe.
    this.deadline = deadline;
    clearTimeout(this.expiryTimer);
    this.expiryTimer = setTimeout(() => this.lock(), deadline - Date.now());
  }

  private async request<T>(path: string, method = 'GET', body?: unknown, extra: Record<string,string> = {}): Promise<T> {
    const scope = this.generation.signal;
    const headers = new Headers(extra);
    const session = this.session();
    if (method !== 'GET') {
      if (!session?.csrfToken) throw new OperatorError(403,'Session verification required.');
      headers.set(session.csrfHeader, session.csrfToken);
      if (body !== undefined && !(body instanceof URLSearchParams)) headers.set('Content-Type','application/json');
    }
    const started = Date.now();
    const response = await fetch(path, {method, mode:'same-origin', credentials:'same-origin', cache:'no-store',
      redirect:'error', headers, body: body instanceof URLSearchParams ? body : JSON.stringify(body),
      signal: AbortSignal.any([scope, AbortSignal.timeout(12000)])});
    scope.throwIfAborted();
    if (!response.ok) {
      const problem = await response.json().catch(() => null);
      scope.throwIfAborted();
      throw new OperatorError(response.status, typeof problem?.detail === 'string' ? problem.detail :
        response.status === 429 ? 'Too many sign-in attempts. Wait a minute and retry.' :
        response.status === 401 ? 'Sign-in was rejected.' : 'The server declined the request.');
    }
    const data = await response.text();
    scope.throwIfAborted();
    if (session?.authenticated && path !== '/operator/logout') this.arm(session, started);
    return data ? JSON.parse(data) as T : undefined as T;
  }

  private async act(action: () => Promise<void>, success = '') {
    if (this.busy()) return;
    const scope = this.generation.signal;
    this.busy.set(true);
    this.error.set('');
    this.message.set('');
    try { await action(); if (!scope.aborted) this.message.set(success); }
    catch (err) {
      if (scope.aborted) return;
      if (err instanceof OperatorError && (err.status === 403 || err.status === 401 && this.session()?.authenticated)) {
        this.lock();
      } else {
        this.error.set(err instanceof OperatorError ? err.message : 'Request unavailable. Refresh the current state before retrying a change.');
      }
    } finally { if (!scope.aborted) this.busy.set(false); }
  }

  checkSession() { return this.act(() => this.loadSession()); }
  private async loadSession() {
    const started = Date.now();
    const session = await this.request<Session>('/operator/session');
    this.session.set(session);
    if (session.authenticated) {
      this.arm(session, started);
      await Promise.all([this.loadHealth(), this.list(0)]);
    }
  }

  signIn(event: SubmitEvent) {
    event.preventDefault();
    if (this.busy()) return;
    const form = event.target as HTMLFormElement;
    const fields = new FormData(form);
    const data = new URLSearchParams({username:String(fields.get('username')),password:String(fields.get('password'))});
    form.reset();
    void this.act(async () => { await this.request('/operator/login','POST',data); await this.loadSession(); });
  }

  signOut() {
    if (!this.session()?.authenticated) return;
    // Dispatch with the current CSRF token, cancel older reads and immediately hide private data.
    this.generation.abort();
    this.generation = new AbortController();
    const logout = this.request('/operator/logout', 'POST');
    this.session.set(null);
    this.clearSelection();
    this.repositories.set(emptyPage());
    this.health.set(null);
    this.newRepository = this.appliedSearch = this.search = '';
    this.busy.set(true);
    this.error.set('');
    this.message.set('');
    const scope = this.generation.signal;
    void logout.then(async () => {
      if (scope.aborted) return;
      this.clear();
      await this.checkSession();
    }).catch(() => {
      if (scope.aborted) return;
      this.clear();
      this.error.set('Sign-out could not be confirmed. Check the session and retry sign-out.');
    });
  }

  private async loadHealth() {
    const scope = this.generation.signal;
    try {
      this.health.set(await this.request<Health>('/operator/api/operations'));
      this.checkedAt.set(new Date().toISOString());
      this.healthError.set(false);
    } catch (err) {
      if (scope.aborted ||
          err instanceof OperatorError && [401,403].includes(err.status)) throw err;
      this.health.set(null);
      this.healthError.set(true);
    }
  }

  refreshHealth() { return this.act(() => this.loadHealth()); }
  filter() {
    this.appliedSearch = this.search.trim();
    return this.act(() => this.list(0), 'Repository search complete.');
  }
  page(page: number) { return this.act(() => this.list(page)); }
  private async list(page: number) {
    this.clearSelection();
    this.loaded.set(false);
    this.repositories.set(emptyPage());
    const params = new URLSearchParams({page:String(page),size:'25',includeInactive:'true',githubOnly:'true',search:this.appliedSearch});
    this.repositories.set(await this.request<Page<Repository>>(registry+'?'+params));
    this.loaded.set(true);
  }
  private path() { return registry + '/' + this.selected()!.id; }
  private select(repository: Repository) {
    this.clearSelection();
    this.selected.set(repository);
    this.repoDraft = {...repository};
  }
  choose(id: string) {
    const repo = this.repositories().items.find(r=>r.id === Number(id));
    if (repo) void this.act(async () => { this.select(repo); await this.details(); });
  }
  private async details() {
    const base = this.path()+'/sync';
    const [policy,status,run] = await Promise.all([
      this.request<Policy>(base+'/policy'), this.request<Status>(base+'/status'),
      this.request<Progress>(base).catch(err => {
        if (err instanceof OperatorError && err.status === 404) return null;
        throw err;
      }),
    ]);
    this.policyDraft = {...policy};
    this.status.set(status);
    this.run.set(run);
  }
  refreshDetails() { return this.act(() => this.details()); }
  register() {
    return this.act(async () => {
      const repo = await this.request<Repository>(registry,'POST',{fullName:this.newRepository.trim()});
      this.newRepository = this.appliedSearch = this.search = '';
      await this.list(0);
      this.select(repo);
      await this.details();
    }, 'Repository registered.');
  }
  private replace(repo: Repository) {
    this.repositories.update(page => ({...page,items:page.items.map(r=>r.id === repo.id ? repo : r)}));
    this.select(repo);
  }
  saveSettings() {
    if (!this.repoDraft) return;
    const {nickname,notes,pinned,syncIntervalMinutes} = this.repoDraft;
    return this.act(async () => {
      this.replace(await this.request<Repository>(this.path(),'PUT',{nickname,notes,pinned:!!pinned,syncIntervalMinutes:syncIntervalMinutes ?? null}));
      await this.details();
    }, 'Repository settings saved.');
  }
  savePolicy() {
    if (!this.policyDraft) return;
    const policy = {...this.policyDraft,startDate:this.policyDraft.startDate?.trim() || null};
    return this.act(async () => { this.policyDraft = await this.request<Policy>(this.path()+'/sync/policy','PUT',policy); },'Backfill policy saved.');
  }
  sync(action: '' | '/backfill' | '/pause' | '/resume') {
    return this.act(async () => {
      await this.request(this.path()+'/sync'+action,'POST');
      await this.details();
    }, 'Synchronization state refreshed.');
  }
  activate() {
    return this.act(async () => {
      this.replace(await this.request<Repository>(this.path()+'/activation','PATCH',{active:!this.selected()!.active}));
      await this.details();
    }, 'Activation updated.');
  }
  ask(intent: Confirmation, event: Event) {
    if (this.busy()) return;
    this.invoker = event.currentTarget instanceof HTMLElement ? event.currentTarget : undefined;
    this.intent = intent;
    this.confirmation = '';
    this.dialog?.nativeElement.showModal();
  }
  closed() {
    this.confirmation = '';
    if (this.invoker?.isConnected) this.invoker.focus();
    this.invoker = undefined;
  }
  confirm() {
    const repo = this.selected();
    if (!repo || this.busy() || !this.intent) return;
    const intent = this.intent;
    if (intent === 'Remove permanently' && (repo.active || this.confirmation !== repo.fullName)) return;
    this.dialog?.nativeElement.close();
    if (intent === 'Deactivate') { void this.activate(); return; }
    void this.act(async () => {
      if (intent === 'Remove permanently') {
        await this.request(this.path(),'DELETE',undefined,{'X-Confirm-Repository':repo.fullName});
        await this.list(0);
      } else {
        await this.request(this.path()+'/sync/publication','PUT',{approved:intent === 'Approve publication'});
        await this.details();
      }
    }, intent === 'Remove permanently' ? 'Repository removed.' : 'Publication decision saved.');
  }
  deadlineFor(verification: string) { return new Date(Date.parse(verification) + 1800000).toISOString(); }
  ngOnDestroy() { this.lifetime.abort(); this.clear(); }
}
