import { Injectable } from '@angular/core';
import { activityParams, atlas, cohort, commitEntry, coverageList, edge, filterError, history, hit, list, operations,
  pullEntry, ranking, reference } from './intelligence-contract';
import type { Atlas, Cohort, CommitEntry, Coverage, Edge, Filters, History, Hit, Operations, PullEntry, Ranking } from './intelligence-contract';

export type Screen = 'commits'|'contributors'|'pulls'|'repositories'|'search'|'system';
export interface Reading {
  coverage: Coverage[];
  received: string;
  deadline: number;
  atlas?: Atlas;
  edges?: Edge[];
  cohorts?: Cohort[];
  operations?: Operations;
  hits?: Hit[];
}

// All paths are fixed here. Delivery configuration supplies the validated origin.
@Injectable({providedIn:'root'})
export class PublicIntelligence {
  private async read(origin:string, path:string, params:URLSearchParams, signal:AbortSignal):Promise<unknown> {
    const response=await fetch(origin+'/api/public/'+path+'?'+params, {
      method:'GET', credentials:'omit', cache:'no-store', redirect:'error',
      signal:AbortSignal.any([signal,AbortSignal.timeout(3000)])
    });
    if (!response.ok || !response.headers.get('content-type')?.includes('application/json')) throw Error('Unavailable');
    const reader=response.body?.getReader();
    if (!reader) throw Error('Missing response');
    const decoder=new TextDecoder();
    let json='', size=0;
    try {
      for (;;) {
        const {value,done}=await reader.read();
        if(done) break;
        size+=value.byteLength;
        if(size>256*1024) throw Error('Oversized response');
        json+=decoder.decode(value,{stream:true});
      }
      return JSON.parse(json+decoder.decode());
    } finally { await reader.cancel().catch(()=>{}); }
  }

  async detail(origin: string, screen: 'commits' | 'pulls' | 'contributors', f: Filters, offset: number,
               coverage: Coverage[], signal: AbortSignal): Promise<{
    commits?: History<CommitEntry>; pulls?: History<PullEntry>; rankings?: Ranking[];
  }> {
    const names = new Set(coverage.map(row => row.fullName));
    const loginMatches = (value: string | null) =>
      !f.contributor || value?.toLowerCase() === f.contributor.toLowerCase();
    const params = activityParams(f, screen === 'contributors');
    if (screen !== 'contributors') params.set('offset', String(offset));
    if (screen === 'commits') {
      const data = await this.read(origin, 'analytics/commit-history', params, signal);
      if (history(data, commitEntry, row => row.fullName + '/' + row.sha) &&
          data.items.every(row => names.has(row.fullName) && loginMatches(row.contributor))) return { commits: data };
    } else if (screen === 'pulls') {
      const data = await this.read(origin, 'analytics/pr-history', params, signal);
      if (history(data, pullEntry, row => row.fullName + '/' + row.number) &&
          data.items.every(row => names.has(row.fullName) && loginMatches(row.contributor))) return { pulls: data };
    } else {
      const data = await this.read(origin, 'analytics/contributor-rankings', params, signal);
      if (list(data, f.limit, ranking, row => row.contributor.toLowerCase()) &&
          data.every(row => loginMatches(row.contributor) && !(f.excludeBots && row.bot))) return { rankings: data };
    }
    throw Error('Invalid public activity');
  }
  async load(origin:string, screen:Screen, f:Filters, q:string, signal:AbortSignal,
             onCoverage:(rows:Coverage[])=>void):Promise<Reading> {
    if(filterError(f)) throw Error('Invalid filters');
    const scoped=new URLSearchParams({limit:'100'});
    if(f.repository) scoped.set('repository',f.repository);
    const rows=await this.read(origin,'analytics/coverage',scoped,signal);
    signal.throwIfAborted();
    if(!coverageList(rows) || rows.some(r=>f.repository && r.fullName!==f.repository)) throw Error('Invalid coverage');
    const now=Date.now();
    const allowed=rows.filter(r=>Date.parse(r.publicationExpiresAt)>now);
    onCoverage(allowed);
    const names=new Set(allowed.map(r=>r.fullName));
    const deadline=Math.min(now+60_000,...allowed.map(r=>Date.parse(r.publicationExpiresAt)));
    const result:Reading={coverage:allowed, received:'', deadline};
    const params=activityParams(f,screen==='contributors'||screen==='pulls');
    if(screen==='system') {
      const data=await this.read(origin,'operations',new URLSearchParams(),signal);
      if (!operations(data)) throw Error('Invalid public operations');
      if (data.eligibleRepositories === 0) {
        result.coverage = [];
        signal.throwIfAborted();
        onCoverage([]);
      } else if (allowed.length !== Math.min(data.eligibleRepositories,100)) throw Error('Inconsistent coverage');
      result.operations=data;
    } else if(allowed.length && screen==='commits') {
      const data=await this.read(origin,'analytics/atlas',params,signal);
      if(!atlas(data,f) || data.repositories.some(r=>!names.has(r.fullName))) throw Error('Invalid atlas');
      result.coverage=data.repositories;
      result.deadline=Math.min(deadline,...data.repositories.map(r=>Date.parse(r.publicationExpiresAt)));
      onCoverage(result.coverage);
      if(result.coverage.length) result.atlas=data;
    } else if(allowed.length && screen==='contributors') {
      const data=await this.read(origin,'analytics/constellation',params,signal);
      if(!list(data,f.limit,edge,r=>r.edgeId) || data.some(e=>!names.has(e.repository) ||
        (f.contributor && e.contributor.toLowerCase()!==f.contributor.toLowerCase()) || (f.excludeBots && e.bot))) throw Error('Invalid relationships');
      result.edges=data;
    } else if(allowed.length && screen==='pulls') {
      const data=await this.read(origin,'analytics/pr-intelligence',params,signal);
      if(!list(data,f.limit,cohort,r=>r.fullName) || data.some(r=>!names.has(r.fullName))) throw Error('Invalid cohorts');
      result.cohorts=data;
    } else if(allowed.length && screen==='search' && f.repository && q) {
      if(!reference(q)) throw Error('Invalid identifier');
      const data=await this.read(origin,'search',new URLSearchParams({repository:f.repository,q,size:'25'}),signal);
      if(!list(data,25,(v):v is Hit=>hit(v,f.repository,q),r=>r.url)) throw Error('Invalid links');
      result.hits=data;
    }
    signal.throwIfAborted();
    if(Date.now()>=result.deadline) throw Error('Expired eligibility');
    result.received=new Date().toISOString();
    return result;
  }
}
