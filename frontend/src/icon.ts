import { Component, input } from '@angular/core';

const paths: Record<string, string> = {
  brand: 'M3 17l5-5 4 3 7-8m-5 0h5v5M5 20h14',
  overview: 'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
  repositories: 'M4 7a2 2 0 0 1 2-2h4l2 2h6a2 2 0 0 1 2 2v9a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1z',
  commits: 'M2 12h6m8 0h6M16 12a4 4 0 1 1-8 0 4 4 0 1 1 8 0Z',
  pulls: 'M6 8v8m12 0v-5a4 4 0 0 0-4-4h-3m3-3-3 3 3 3M8 6a2 2 0 1 1-4 0 2 2 0 1 1 4 0Zm0 12a2 2 0 1 1-4 0 2 2 0 1 1 4 0Zm12 0a2 2 0 1 1-4 0 2 2 0 1 1 4 0Z',
  contributors: 'M16 21v-2a4 4 0 0 0-4-4H7a4 4 0 0 0-4 4v2m19 0v-2a4 4 0 0 0-3-4m-2-11a4 4 0 0 1 0 7M13.5 7a4 4 0 1 1-8 0 4 4 0 1 1 8 0Z',
  search: 'm21 21-5-5M18 10a8 8 0 1 1-16 0 8 8 0 1 1 16 0Z',
  system: 'M3 12h4l3-7 4 14 3-7h4',
  lock: 'M6 10h12v10H6zM8 10V7a4 4 0 0 1 8 0v3',
  menu: 'M4 6h16M4 12h16M4 18h16',
  arrow: 'M9 6l6 6-6 6',
  external: 'M7 17 17 7M7 7h10v10',
  calendar: 'M7 3v4m10-4v4M4 9h16M5 5h14a1 1 0 0 1 1 1v14H4V6a1 1 0 0 1 1-1Z',
  refresh: 'M20 7v5h-5M4 17v-5h5m10-2a7 7 0 0 0-12-4M5 14a7 7 0 0 0 12 4',
  flask: 'M9 3h6m-5 0v6l-5 8a2 2 0 0 0 2 3h10a2 2 0 0 0 2-3l-5-8V3M8 14h8',
};

@Component({
  selector: 'dd-icon',
  template: '<svg viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round"><path [attr.d]="path()"/></svg>',
})
export class Icon {
  readonly name = input.required<string>();
  path() { return paths[this.name()] ?? paths['overview']; }
}
