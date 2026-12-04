import { Component, inject, signal } from '@angular/core';
import { NavigationEnd, Router, RouterLink, RouterOutlet } from '@angular/router';
import { toSignal } from '@angular/core/rxjs-interop';
import { filter, map } from 'rxjs';
import { Api } from './api';
import { Icon } from './icon';
import { ThemeButton } from './theme';
import { provideHttpClient } from '@angular/common/http';
import { staticDelivery, desk, operatorRoutes } from './delivery-mode';
import { links } from './workspace-links';

@Component({
  selector: 'dd-workspace',
  imports: [RouterOutlet, RouterLink, Icon, ThemeButton],
  template: `

    <div class="app-shell">
      <aside class="rail" [class.open]="open()">
        <a class="wordmark" routerLink="/">
          <span class="insignia" aria-hidden="true"><i></i><i></i><i></i></span><div>DevDynamics<small>Engineering observatory</small></div>
        </a>
        <nav id="primary-navigation" aria-label="Main navigation">
          @for (link of links; track link.path) {
            <a [routerLink]="'/' + link.path" [queryParams]="workspace()" [class.current]="current(link.path)"
               [attr.aria-current]="current(link.path) ? 'page' : null"
               (click)="open.set(false)" [class.rail-last]="$last">
              <dd-icon [name]="link.icon" />{{link.name}}
            </a>
          }
          @if (!isStatic) { <a routerLink="/operator" [attr.aria-current]="current('operator') ? 'page' : null" [class.current]="current('operator')" (click)="open.set(false)"><dd-icon name="lock"/>Operator workspace</a> }
        </nav>
        <div class="rail-foot">
          <span class="workspace-mark"><dd-icon [name]="current('operator') ? 'lock' : !isStatic && demo() ? 'flask' : 'repositories'" /></span>
          <div><strong>{{current('operator') ? 'Operator workspace' : isStatic ? 'Public GitHub analytics' : demo() ? 'Demo workspace' : 'GitHub workspace'}}</strong>
            <small>{{current('operator') ? 'Same-origin administration' : isStatic ? 'Read-only viewer' : demo() ? 'Read-only sample data' : 'Local operator access'}}</small></div>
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
          <div class="top-actions"><dd-theme/>
            <a class="quiet global-search" routerLink="/search" [queryParams]="workspace()" aria-label="Search activity"><dd-icon name="search" /><span>Search activity</span></a>
            @if (current('operator')) { <span class="workspace-label">Operator workspace</span> }
            @else if (isStatic) { <span class="workspace-label">GitHub analytics</span> }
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
export class Workspace {
  readonly isStatic = staticDelivery;
  readonly api = staticDelivery ? null : inject(Api);
  private readonly router = inject(Router);
  readonly url = toSignal(this.router.events.pipe(filter(event => event instanceof NavigationEnd),
    map(event => event.urlAfterRedirects)), { initialValue: this.router.url });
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
    void this.router.navigate(['/dashboard'], { queryParams: github ? { workspace: 'github' } : {} });
  }
}

export const routes = [
    { path: '', component: Workspace, providers: staticDelivery ? [] : [provideHttpClient(), Api], children: [
      ...operatorRoutes,
      ...links.map(link => ({ path: link.path, loadComponent: desk, data: { screen: link.path === 'dashboard' ? 'overview' : link.path } })),
      { path: 'repositories/:id', loadComponent: desk, data: { screen: 'detail' } },
    ] },
];
