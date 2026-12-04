import { Component, inject } from '@angular/core';
import { bootstrapApplication } from '@angular/platform-browser';
import { Router, RouterOutlet, provideRouter, withInMemoryScrolling } from '@angular/router';
import { Theme } from './theme';

@Component({selector:'dd-app',imports:[RouterOutlet],template:`
  <a class="skip" href="#main" (click)="skip($event)">Skip to content</a><router-outlet/>`})
class App {
  readonly theme=inject(Theme);
  skip(event:Event){event.preventDefault();document.getElementById('main')?.focus();}
}

bootstrapApplication(App, {
  providers: [provideRouter([
    { path: '', pathMatch:'full', canActivate:[(route) => ['repository', 'repositoryId', 'from', 'to', 'contributor', 'workspace', 'page'].some(key => route.queryParamMap.has(key))
        ? inject(Router).createUrlTree(['/dashboard'], {queryParams:route.queryParams}) : true],
      loadComponent: () => import('./landing').then(m => m.Landing) },
    { path: '', loadChildren: () => import('./workspace').then(m => m.routes) },
    { path: '**', redirectTo: '' },
  ], withInMemoryScrolling({scrollPositionRestoration:'enabled', anchorScrolling:'enabled'}))],
}).catch(console.error);
