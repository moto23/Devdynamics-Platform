import { Component, inject, signal } from '@angular/core';
import { provideHttpClient } from '@angular/common/http';
import { bootstrapApplication } from '@angular/platform-browser';
import { NavigationEnd, Router, RouterLink, RouterOutlet, provideRouter } from '@angular/router';
import { toSignal } from '@angular/core/rxjs-interop';
import { filter, map } from 'rxjs';
import { Api } from './api';
import { Icon } from './icon';
import { Desk } from './desk';
import { staticDelivery } from './delivery-mode';

const links = [
  { name: 'Overview', icon: 'overview', path: '' },
  { name: 'Repositories', icon: 'repositories', path: 'repositories' },
  { name: 'Commits', icon: 'commits', path: 'commits' },
  { name: 'Pull requests', icon: 'pulls', path: 'pulls' },
  { name: 'Contributors', icon: 'contributors', path: 'contributors' },
  { name: 'Search', icon: 'search', path: 'search' },
  { name: 'System health', icon: 'system', path: 'system' },
];

@Component({
  selector: 'dd-app',
  imports: [RouterOutlet, RouterLink, Icon],
  template: `
    <a class="skip" href="#main">Skip to content</a>
    <div class="app-shell">
      <aside class="rail" [class.open]="open()">
        <a class="wordmark" routerLink="/" [queryParams]="workspace()" aria-label="DevDynamics overview">
          <span class="brand-mark"><dd-icon name="brand" /></span><div>DevDynamics<small>Engineering analytics</small></div>
        </a>
        <nav id="primary-navigation" aria-label="Main navigation">
          @for (link of links; track link.path) {
            <a [routerLink]="'/' + link.path" [queryParams]="workspace()" [class.current]="current(link.path)"
               [attr.aria-current]="current(link.path) ? 'page' : null"
               (click)="open.set(false)" [class.rail-last]="$last">
              <dd-icon [name]="link.icon" />{{link.name}}
            </a>
          }
        </nav>
        <div class="rail-foot">
          <span class="workspace-mark"><dd-icon [name]="demo() ? 'flask' : 'repositories'" /></span>
          <div><strong>{{isStatic ? 'Public GitHub analytics' : demo() ? 'Demo workspace' : 'GitHub workspace'}}</strong>
            <small>{{isStatic ? 'Read-only viewer' : demo() ? 'Read-only sample data' : 'Local operator access'}}</small></div>
        </div>
      </aside>
      <div class="app-body">
        <header class="topbar">
          <div class="top-name">
            <button class="menu-button quiet" type="button" aria-label="Toggle navigation" aria-controls="primary-navigation"
              [attr.aria-expanded]="open()" (click)="open.set(!open())"><dd-icon name="menu" /></button>
            <span class="desktop-crumb">Workspace</span><dd-icon class="desktop-crumb" name="arrow" />
            <strong>{{title()}}</strong>
          </div>
          <div class="top-actions">
            <a class="quiet global-search" routerLink="/search" [queryParams]="workspace()" aria-label="Search activity"><dd-icon name="search" /><span>Search activity</span></a>
            @if (isStatic) { <span class="workspace-label">GitHub analytics</span> }
            @else if (api?.operator()) {
              <select name="workspace" aria-label="Workspace" [value]="demo() ? 'demo' : 'github'" (change)="changeWorkspace($event)">
                <option value="demo">Demo workspace</option><option value="github">GitHub workspace</option>
              </select>
            } @else { <span class="workspace-label"><dd-icon name="flask" />Demo workspace</span> }
          </div>
        </header>
        <main id="main" tabindex="-1"><router-outlet /></main>
      </div>
    </div>
  `,
})
class App {
  readonly isStatic = staticDelivery;
  readonly api = staticDelivery ? null : inject(Api);
  private readonly router = inject(Router);
  readonly url = toSignal(this.router.events.pipe(filter(event => event instanceof NavigationEnd),
    map(event => event.urlAfterRedirects)), { initialValue: '/' });
  readonly open = signal(false);
  readonly links = links;
  demo() { return !this.api?.operator() || this.router.parseUrl(this.url()).queryParams['workspace'] !== 'github'; }
  workspace() { return this.demo() ? {} : { workspace: 'github' }; }
  current(path: string) { return path === this.url().split(/[/?#]/)[1]; }
  title() {
    if (this.current('operator')) return 'Operator';
    return links.find(link => this.current(link.path))?.name ?? 'Overview';
  }
  changeWorkspace(event: Event) {
    const github = (event.target as HTMLSelectElement).value === 'github';
    void this.router.navigate(['/'], { queryParams: github ? { workspace: 'github' } : {} });
  }
}

const staticDesk = () => import('./public-desk').then(module => module.PublicDesk);
bootstrapApplication(App, {
  providers: [provideHttpClient(), provideRouter([
    ...(staticDelivery ? [] : [{ path: 'operator', loadComponent: () => import('./operator').then(module => module.Operator) }]),
    ...links.map(link => ({ path: link.path, ...(staticDelivery ? { loadComponent: staticDesk } : { component: Desk }),
      data: { screen: link.path || 'overview' } })),
    { path: 'repositories/:id', ...(staticDelivery ? { loadComponent: staticDesk } : { component: Desk }), data: { screen: 'detail' } },
    { path: '**', redirectTo: '' },
  ])],
}).catch(console.error);
