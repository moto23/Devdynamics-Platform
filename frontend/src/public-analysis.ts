import {Component, DestroyRef, computed, effect, inject, input, signal, untracked} from '@angular/core';
import {DatePipe} from '@angular/common';
import {ActivatedRoute, Router, RouterLink} from '@angular/router';
import {toSignal} from '@angular/core/rxjs-interop';
import {SnapshotDelivery} from './snapshot-delivery';
import {PublicIntelligence, type Reading, type Screen} from './public-intelligence';
import {date, filterError, filters, login, reference, snapshotDays} from './intelligence-contract';
import {RelationshipMap} from './relationship-map';

const titles:Record<Screen,string> = {
  commits:'Activity atlas', contributors:'Contributor constellation', pulls:'PR intelligence',
  repositories:'Repository coverage', system:'Public operations', search:'Search activity'
};
@Component({
  selector:'dd-public-analysis', imports:[RouterLink, RelationshipMap, DatePipe],
  templateUrl:'./public-analysis.html',styleUrl:'./public-analysis.css'
})
export class PublicAnalysis {
  readonly screen=input.required<Screen>();
  readonly delivery=inject(SnapshotDelivery);
  private readonly api=inject(PublicIntelligence);
  private readonly route=inject(ActivatedRoute);
  private readonly router=inject(Router);
  private readonly query=toSignal(this.route.queryParamMap,{initialValue:this.route.snapshot.queryParamMap});
  readonly title=computed(()=>titles[this.screen()]);
  readonly dated=computed(()=>['commits','contributors','pulls'].includes(this.screen()));
  readonly f=computed(()=>{
    const f=filters(this.query());
    if(!this.dated()) return {...filters(new URLSearchParams()),repository:this.screen()==='system'?'':f.repository};
    return f;
  }, {equal:(a,b)=>JSON.stringify(a)===JSON.stringify(b)});
  readonly q=computed(()=>this.query().get('q')?.trim() ?? '');
  readonly error=computed(()=>filterError(this.f()) || (this.screen()==='search' && this.q() &&
    (!reference(this.q()) || !this.f().repository) ? 'Choose a repository and enter a hexadecimal SHA prefix or an exact PR number.' : ''));
  private readonly tick=signal(0);
  readonly reading=signal<Reading|null>(null);
  readonly pending=signal(false);
  readonly failed=signal(false);
  readonly refreshDue=signal(false);
  readonly details=signal<Awaited<ReturnType<PublicIntelligence['detail']>> | null>(null);
  readonly detailStatus=signal<'loading'|'unavailable'|null>(null);
  readonly historyPage=computed(()=>{
    const page=Number(this.query().get('page') ?? 1);
    return Number.isInteger(page) && page >= 1 && page <= 401 ? page : 1;
  });
  readonly blocked=computed(()=>['withdrawn','invalid'].includes(this.delivery.gate()));
  readonly repos=computed(()=>this.delivery.repositories().filter(r=>!this.f().repository || r.fullName===this.f().repository));
  readonly snapshot=computed(()=>!this.blocked() && !this.error() && !this.reading() && this.repos().length ? this.delivery.current() : null);
  readonly offlineDays=computed(()=>{
    const source=this.snapshot();
    return source ? snapshotDays(this.repos(),this.f(),source.snapshot.coverageStart,source.snapshot.generatedAt.slice(0,10)) : [];
  });
  readonly days=computed(()=>this.reading()?.atlas?.days ?? this.offlineDays());
  readonly active=computed(()=>this.days().some(d=>d.commits+d.pullRequestsMerged+d.pullRequestsOpened>0));
  readonly leading=computed(()=>{
    const start=this.days()[0]?.day;
    return start ? Array.from({length:(new Date(start).getUTCDay()+6)%7},(_,i)=>i) : [];
  });
  readonly day=computed(()=>{
    const rows=this.days(), selected=this.query().get('day');
    return selected ? rows.find(d=>d.day===selected) : [...rows].reverse().find(d=>d.commits+d.pullRequestsOpened+d.pullRequestsMerged>0) ?? rows.at(-1);
  });
  readonly edges=computed(()=>this.reading()?.edges ?? []);
  readonly cohorts=computed(()=>this.reading()?.cohorts ?? []);
  readonly oldest=computed(()=>Math.max(1,...this.cohorts().map(r=>r.oldestOpenHours??0)));
  readonly selected=computed(()=>{
    const id=this.query().get('node');
    for(const e of this.edges()){
      if(e.repositoryNode===id)return {id,name:e.repository,repository:e.repository,contributor:''};
      if(e.contributorNode===id)return {id,name:e.contributor,repository:'',contributor:e.contributor};
    }
    return null;
  });
  readonly options=computed(()=>this.reading()?.coverage.map(r=>r.fullName) ?? this.delivery.repositories().map(r=>r.fullName));
  readonly partial=computed(()=>{
    if(!this.dated()) return false;
    const f=this.f(), rows=this.reading()?.coverage;
    // Watermarks establish an upper boundary only. Neither projection supplies a certified historical lower bound.
    if(rows) return rows.some(r=>!r.commitsCoveredThrough || !r.pullsCoveredThrough ||
      r.commitsCoveredThrough.slice(0,10)<=f.through || r.pullsCoveredThrough.slice(0,10)<=f.through);
    return !!this.snapshot();
  });
  readonly supportedSnapshot=computed(()=>!!this.snapshot() && !this.f().contributor && !this.f().excludeBots &&
    ['commits','pulls','repositories','system'].includes(this.screen()));
  readonly status=computed(()=>{
    if(this.error()) return 'Invalid filters';
    if(this.blocked()) return this.delivery.gate()==='withdrawn'?'Withdrawn':'Unavailable';
    const r=this.reading();
    if(r){
      const empty=!r.coverage.length || this.screen()==='contributors' && !this.edges().length ||
        this.screen()==='pulls' && !this.cohorts().length || this.screen()==='commits' && !this.active() ||
        this.screen()==='search' && !!this.q() && !r.hits?.length;
      return empty?'Empty':'Live API';
    }
    if(this.supportedSnapshot()) return this.snapshot()?.source==='snapshot'?'Snapshot':'Live API export';
    if(this.pending() || this.delivery.gate()==='checking' && !this.delivery.unavailable())return 'Loading';
    if(this.delivery.gate()==='expired' || this.delivery.publicationNote().includes('expired'))return 'Expired';
    return 'Unavailable';
  });
  constructor(){
    const visible=()=>this.retry();
    document.addEventListener('visibilitychange',visible);
    inject(DestroyRef).onDestroy(()=>document.removeEventListener('visibilitychange',visible));
    effect(cleanup=>{
      const screen=this.screen(), f=this.f(), q=this.q(), origin=this.delivery.config()?.publicApiOrigin;
      const gate=this.delivery.gate();
      this.delivery.current()?.snapshot.id; // A replaced source also invalidates derived relationships.
      this.tick();
      this.reading.set(null);this.pending.set(false);this.failed.set(false);this.refreshDue.set(false);
      if(!origin || this.error() || this.blocked() || gate==='checking' || document.hidden)return;
      const request=new AbortController();
      let timer:ReturnType<typeof setTimeout>|undefined;
      cleanup(()=>{request.abort();clearTimeout(timer);});
      this.pending.set(true);
      void this.api.load(origin,screen,f,q,request.signal,rows=>{
        if(!request.signal.aborted) untracked(()=>this.delivery.restrictSnapshot(rows,f.repository));
      }).then(result=>{
        if(request.signal.aborted)return;
        this.reading.set(result);
        timer=setTimeout(()=>{this.reading.set(null);this.refreshDue.set(true);}, Math.max(0,result.deadline-Date.now()));
      }).catch(()=>{if(!request.signal.aborted)this.failed.set(true);})
        .finally(()=>{if(!request.signal.aborted)this.pending.set(false);});
    });
    effect(cleanup=>{
      const reading=this.reading(), screen=this.screen(), f=this.f(), page=this.historyPage();
      const origin=this.delivery.config()?.publicApiOrigin;
      this.details.set(null); this.detailStatus.set(null);
      if (!origin || !reading?.coverage.length || this.blocked() ||
          (screen !== 'commits' && screen !== 'pulls' && screen !== 'contributors')) return;
      const request=new AbortController();
      cleanup(()=>request.abort());
      this.detailStatus.set('loading');
      void this.api.detail(origin, screen, f, (page-1)*25, reading.coverage, request.signal).then(data=>{
        if (request.signal.aborted || Date.now() >= reading.deadline) return;
        this.details.set(data); this.detailStatus.set(null);
      }).catch(()=>{if(!request.signal.aborted)this.detailStatus.set('unavailable');});
    });
  }
  retry(){this.tick.update(n=>n+1);}
  apply(event:Event){
    event.preventDefault();
    const form=new FormData(event.target as HTMLFormElement);
    const fields:Record<string,string|null>={to:null,day:null,node:null,page:null};
    for(const key of ['from','through','repository','contributor','limit','q'])fields[key]=String(form.get(key)??'').trim() || null;
    fields['excludeBots']=form.has('excludeBots')?'true':null;
    void this.router.navigate([],{relativeTo:this.route,queryParams:fields,queryParamsHandling:'merge'})
      .then(changed=>{if(!changed)this.retry();});
  }
  update(fields:Record<string,string|null>){
    void this.router.navigate([],{relativeTo:this.route,queryParams:fields,queryParamsHandling:'merge'});
  }
  pick(id:string){this.update({node:this.selected()?.id===id?null:id});}
  go(page:number){if(page>=1 && page<=401)this.update({page:page===1?null:String(page)});}
  selectDay(day:string){if(date(day))this.update({day});}
  hour(n:number|null){return n===null?'Unavailable':new Intl.NumberFormat('en',{maximumFractionDigits:1}).format(n)+' h';}
  loginLink(name:string){return login(name) && !name.endsWith('[bot]') ? 'https://github.com/'+name : null;}
}
