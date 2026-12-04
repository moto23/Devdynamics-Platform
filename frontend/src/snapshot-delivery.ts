import { Injectable, OnDestroy, computed, signal } from '@angular/core';
import { MAX_SNAPSHOT_BYTES, matchesManifest, Snapshot, validManifest, validSnapshot } from './snapshot-contract';
import { staticDelivery } from './delivery-mode';

interface Config { publicApiOrigin: string; operatorOrigin: string; publicationUrl?: string }
type Source = 'snapshot' | 'live';

@Injectable({ providedIn: 'root' })
export class SnapshotDelivery implements OnDestroy {
  readonly current = signal<{ snapshot: Snapshot; source: Source } | null>(null);
  readonly gate = signal<'checking'|'open'|'withdrawn'|'expired'|'invalid'|'missing'>('checking');
  private readonly exclusions = signal(new Map<string,number>());
  readonly repositories = computed(() => {
    const snapshot=this.current()?.snapshot;
    if (!snapshot) return [];
    return snapshot.repositories.filter(r => Date.parse(snapshot.generatedAt) > (this.exclusions().get(r.fullName) ?? 0));
  });

  // A successful scoped public read can invalidate older snapshot rows, even on another route.
  restrictSnapshot(rows: {fullName:string; publicationExpiresAt:string}[], repository: string) {
    const snapshot = this.current()?.snapshot;
    if (!snapshot) return;
    const now = Date.now();
    const next = new Map([...this.exclusions()].filter(([,at]) => at >= now - 1_800_000));
    for (const repo of snapshot.repositories) {
      if (repository && repo.fullName !== repository) continue;
      const verified = rows.find(row => row.fullName === repo.fullName);
      // An older export may outlive a live reading only within the authoritative deadline.
      if (!verified || Date.parse(verified.publicationExpiresAt) < Date.parse(snapshot.expiresAt)) {
        next.set(repo.fullName, Math.max(now, Date.parse(snapshot.generatedAt)));
      }
    }
    this.exclusions.set(next);
  }
  readonly unavailable = signal(false);
  readonly publicationNote = signal('The publication source is currently unavailable.');
  readonly refreshing = signal(false);
  readonly config = signal<Config | null>(null);
  private readonly lifetime = new AbortController();
  private liveRequest?: AbortController;
  private expiry?: ReturnType<typeof setTimeout>;
  private manifestCheck?: ReturnType<typeof setInterval>;
  private latestManifest = '';
  private manifestRead = 0;
  private liveObserved = 0;
  private started = false;

  start() {
    if (this.started) return;
    this.started = true;
    void this.initialise();
    document.addEventListener('visibilitychange', this.onVisibility);
  }

  private readonly onVisibility = () => {
    this.expire();
    if (!document.hidden && this.config()) {
      if (staticDelivery) void this.readManifest();
      else if (!this.current()) void this.refresh();
    }
  };

  async refresh() {
    const origin = this.config()?.publicApiOrigin;
    if (!origin || ['withdrawn','invalid','checking'].includes(this.gate())) return;
    this.liveRequest?.abort();
    const request = new AbortController();
    this.liveRequest = request;
    const signal = AbortSignal.any([this.lifetime.signal, request.signal]);
    this.refreshing.set(true);
    try {
      for (const delay of [0, 500, 1500]) {
        if (delay) await this.pause(delay, signal);
        if (signal.aborted) return;
        try {
          const { text, now } = await this.read(origin + '/api/public/snapshot', MAX_SNAPSHOT_BYTES, 2500, signal);
          const payload: unknown = JSON.parse(text);
          if (!validSnapshot(payload, now)) throw new Error('Invalid live data.');
          if (!signal.aborted) this.adopt(payload, 'live');
          return;
        } catch {
          // A timeout or unavailable API does not replace an eligible snapshot.
        }
      }
    } finally {
      if (this.liveRequest === request) this.refreshing.set(false);
      this.expire();
    }
  }

  private async initialise() {
    if (!staticDelivery) {
      const origin = location.origin;
      this.config.set({ publicApiOrigin: origin, operatorOrigin: origin });
      this.gate.set('missing');
      await this.refresh();
      if (!this.current()) this.unavailable.set(true);
      return;
    }
    await this.read('/delivery/config.json', 2048, 2000, this.lifetime.signal).then(({text}) => {
      const value = JSON.parse(text) as Partial<Config>;
      const approved = (origin: unknown) => typeof origin === 'string' &&
        (/^https:\/\/[\w.-]+(?::\d{1,5})?$/.test(origin) || /^http:\/\/(localhost|127\.0\.0\.1):\d{1,5}$/.test(origin));
      const publication = value.publicationUrl;
      const publicPointer = !publication || /^https:\/\/[a-z0-9.-]+(?::\d{1,5})?\/[a-z0-9/_-]+\.json$/.test(publication);
      if (publicPointer && (value.publicApiOrigin === '' || approved(value.publicApiOrigin)) &&
          (value.operatorOrigin === '' || approved(value.operatorOrigin))) {
        this.config.set(value as Config);
      }
    }).catch(() => {});
    if (this.config()) {
      await this.readManifest();
      if (!this.lifetime.signal.aborted) void this.refresh();
    }
    if (this.lifetime.signal.aborted) return;
    this.unavailable.set(!this.current());
    this.manifestCheck = setInterval(() => {
      this.expire();
      if (!document.hidden && this.config()) void this.readManifest();
    }, this.config()?.publicationUrl ? 60_000 : 30_000);
  }

  private async readManifest() {
    const revision = ++this.manifestRead;
    try {
      const publication = this.config()?.publicationUrl;
      const { text, now } = await this.read(publication || '/delivery/manifest.json',
        publication ? 768 * 1024 : 4096, 2000, this.lifetime.signal);
      if (revision !== this.manifestRead) return;
      const parsed = JSON.parse(text);
      const manifest: unknown = publication ? parsed?.manifest : parsed;
      if (!validManifest(manifest, now)) {
        const deadline = parsed?.manifest?.expiresAt ?? parsed?.expiresAt;
        this.gate.set(typeof deadline === 'string' && Date.parse(deadline) <= now ? 'expired' : 'invalid');
        this.withdraw(typeof deadline === 'string' && Date.parse(deadline) <= now
          ? 'The snapshot expired. Activity will appear after a fresh publication.'
          : 'The publication could not be verified.');
        return;
      }
      if (manifest.state === 'withdrawn') {
        this.gate.set('withdrawn');
        this.withdraw('The publisher has withdrawn this snapshot.');
        return;
      }
      const fingerprint = [manifest.id, manifest.sha256, manifest.generatedAt, manifest.expiresAt].join('|');
      if (this.latestManifest === fingerprint) return;
      this.liveRequest?.abort();
      this.current.set(null);
      this.gate.set('checking');
      // A pointer change removes the prior static payload before fetching the replacement.
      this.withdraw();
      const payload = publication
        ? { text: parsed.payload, bytes: new TextEncoder().encode(parsed.payload), now }
        : await this.read('/delivery/snapshot-' + manifest.id + '.json', MAX_SNAPSHOT_BYTES, 2500, this.lifetime.signal);
      if (typeof payload.text !== 'string' || payload.bytes.length > MAX_SNAPSHOT_BYTES) throw new MissingAsset();
      const snapshot: unknown = JSON.parse(payload.text);
      const sha = [...new Uint8Array(await crypto.subtle.digest('SHA-256', payload.bytes))]
        .map(value => value.toString(16).padStart(2, '0')).join('');
      if (revision !== this.manifestRead) return;
      if (validSnapshot(snapshot, Math.max(payload.now, Date.now())) && matchesManifest(manifest, snapshot, sha)) {
        this.gate.set('open');
        this.latestManifest = fingerprint;
        if (this.current()?.source !== 'live' && Date.parse(snapshot.generatedAt) > this.liveObserved) {
          this.adopt(snapshot, 'snapshot');
        }
      } else {
        this.gate.set('invalid');
        this.withdraw();
      }
    } catch (failure) {
      if (revision !== this.manifestRead) return;
      if (failure instanceof MissingAsset || failure instanceof SyntaxError) {
        this.gate.set(failure instanceof AbsentAsset && !this.latestManifest && this.gate()==='checking' ? 'missing' : 'invalid');
        this.withdraw();
      } else if (this.gate()==='checking') this.gate.set('missing');
      // Preserve an already accepted snapshot during a transient CDN error, up to its original deadline.
      if (!this.current()) this.latestManifest = '';
    }
    if (!this.current()) this.unavailable.set(true);
  }

  private withdraw(note = 'The publication could not be verified.') {
    if (['withdrawn','invalid'].includes(this.gate())) this.liveRequest?.abort();
    this.publicationNote.set(note);
    this.latestManifest = '';
    if (this.current()?.source === 'snapshot' || ['invalid','withdrawn'].includes(this.gate())) this.current.set(null);
    if (!this.current()) this.unavailable.set(true);
  }

  private adopt(snapshot: Snapshot, source: Source) {
    if (this.lifetime.signal.aborted || ['invalid','withdrawn'].includes(this.gate())) return;
    this.current.set(snapshot.repositories.length ? { snapshot, source } : null);
    this.unavailable.set(!snapshot.repositories.length);
    if (!snapshot.repositories.length) this.publicationNote.set('The source returned no eligible public repositories.');
    if (source === 'live') this.liveObserved = Math.max(this.liveObserved, Date.parse(snapshot.generatedAt));
    clearTimeout(this.expiry);
    this.expiry = setTimeout(() => {
      if (this.current()?.snapshot === snapshot) this.clearExpired();
    }, Math.max(0, Date.parse(snapshot.expiresAt) - Date.now()));
  }

  private expire() {
    const snapshot = this.current()?.snapshot;
    if (snapshot && Date.parse(snapshot.expiresAt) <= Date.now()) this.clearExpired();
  }

  private clearExpired() {
    this.publicationNote.set('The snapshot expired. Activity will appear after a fresh publication.');
    this.current.set(null);
    this.unavailable.set(true);
  }

  private async read(url: string, cap: number, timeout: number, signal: AbortSignal) {
    const response = await fetch(url, { signal: AbortSignal.any([signal, AbortSignal.timeout(timeout)]),
      cache: 'no-store', credentials: 'omit', redirect: 'error' });
    if (response.status === 404 || response.status === 410) throw new AbsentAsset();
    if (!response.ok) throw new Error('Unavailable.');
    if (!response.headers.get('content-type')?.includes('application/json')) throw new MissingAsset();
    const reader = response.body?.getReader();
    if (!reader) throw new MissingAsset();
    const buffer = new Uint8Array(cap);
    let size = 0;
    try {
      while (true) {
        const chunk = await reader.read();
        if (chunk.done) break;
        if (size + chunk.value.length > cap) throw new MissingAsset();
        buffer.set(chunk.value, size);
        size += chunk.value.length;
      }
    } finally { await reader.cancel().catch(() => {}); }
    const bytes = buffer.slice(0, size);
    return { bytes, text: new TextDecoder().decode(bytes),
      now: Math.max(Date.now(), Date.parse(response.headers.get('date') ?? '') || 0) };
  }

  private pause(delay: number, signal: AbortSignal) {
    return new Promise<void>(resolve => {
      const timer = setTimeout(() => { signal.removeEventListener('abort', stop); resolve(); }, delay);
      const stop = () => { clearTimeout(timer); resolve(); };
      if (signal.aborted) stop();
      else signal.addEventListener('abort', stop, { once: true });
    });
  }

  ngOnDestroy() {
    this.lifetime.abort();
    clearTimeout(this.expiry);
    clearInterval(this.manifestCheck);
    document.removeEventListener('visibilitychange', this.onVisibility);
  }
}

class MissingAsset extends Error {}

class AbsentAsset extends MissingAsset {}
