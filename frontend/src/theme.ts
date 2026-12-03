import { Component, Injectable, inject, signal } from '@angular/core';
@Injectable({providedIn:'root'})
export class Theme {
  readonly light=signal(false);
  constructor(){
    let saved:string|null=null;
    try { saved=localStorage.getItem('dd-appearance'); } catch {}
    this.apply(saved ? saved==='light' : matchMedia('(prefers-color-scheme: light)').matches);
  }
  toggle(){this.apply(!this.light()); try{localStorage.setItem('dd-appearance',this.light()?'light':'dark');}catch{}}
  private apply(light:boolean){this.light.set(light);document.documentElement.dataset['theme']=light?'light':'dark';}
}
@Component({selector:'dd-theme',template:`<button class="appearance" type="button" (click)="theme.toggle()"
 [attr.aria-label]="theme.light()?'Switch to dark theme':'Switch to light theme'">
 <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.5" aria-hidden="true">
 <circle cx="12" cy="12" r="8"/><path d="M12 4a8 8 0 0 1 0 16z" fill="currentColor"/></svg></button>`})
export class ThemeButton {readonly theme=inject(Theme);}
