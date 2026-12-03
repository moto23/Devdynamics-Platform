import {Component,computed,input,output} from '@angular/core';
import type {Edge} from './intelligence-contract';

@Component({
  selector:'dd-relationships',
  template:`
    <figure><figcaption>Repository–contributor relationships</figcaption>
      <p>Line width reflects commits plus opened PRs. The map shows the first {{visible().length}} of {{edges().length}} returned relationships.</p>
      <svg [attr.viewBox]="'0 0 720 '+height()" role="group" aria-label="Interactive relationship map">
        @for(edge of visible();track edge.edgeId){
          <path [attr.d]="path(edge)" [attr.stroke-width]="1+6*Math.sqrt((edge.commits+edge.pullRequests)/maximum())"
            [class.muted]="selected() && !connected(edge)" fill="none"/>
        }
        @for(node of nodes();track node.id){
          <g tabindex="0" role="button" [attr.aria-label]="'Select '+node.label" [attr.aria-pressed]="selected()===node.id"
             [attr.transform]="'translate('+node.x+' '+node.y+')'" (click)="pick.emit(node.id)"
             (keydown.enter)="pick.emit(node.id)" (keydown.space)="$event.preventDefault();pick.emit(node.id)">
            <title>{{node.label}}</title>
            <circle r="7" [class.active]="selected()===node.id"/><text [attr.x]="node.left?-14:14"
              [attr.text-anchor]="node.left?'end':'start'">{{node.label.length>27 ? node.label.slice(0,25)+'…' : node.label}}</text>
          </g>
        }
      </svg>
    </figure>
    <div class="table-scroll"><table><caption>All returned relationships, ordered by activity</caption>
      <thead><tr><th>Repository</th><th>Contributor</th><th>Commits</th><th>PRs opened</th></tr></thead>
      <tbody>@for(e of edges();track e.edgeId){<tr [class.selected]="connected(e) && selected()">
        <td><button (click)="pick.emit(e.repositoryNode)" [attr.aria-pressed]="selected()===e.repositoryNode">{{e.repository}}</button></td>
        <td><button (click)="pick.emit(e.contributorNode)" [attr.aria-pressed]="selected()===e.contributorNode">{{e.contributor}}</button>
        @if(e.bot){ <small>Bot</small> }</td><td>{{e.commits}}</td><td>{{e.pullRequests}}</td></tr>}</tbody>
    </table></div>
  `,
  styles:[`
    :host,svg{display:block;width:100%}figure{margin:0 0 1.5rem}figure p,caption,small{color:var(--color-muted)}
    figcaption{font-weight:700}svg{max-height:490px;background:var(--color-paper-2);margin-top:1rem}
    path{stroke:var(--brand);opacity:.66}.muted{opacity:.12}circle{fill:var(--color-paper);stroke:var(--brand);stroke-width:2}
    .active,g:focus-visible circle{fill:var(--color-accent)}g{cursor:pointer}text{font:15px var(--font-body);fill:var(--color-ink);dominant-baseline:middle}
    table{border-collapse:collapse;width:100%;min-width:32rem;font-variant-numeric:tabular-nums}.table-scroll{overflow-x:auto}
    td,th{padding:.6rem;text-align:left;border-bottom:1px solid var(--color-rule)}caption{text-align:left}
    button{color:var(--color-accent);background:transparent;border:0;text-decoration:underline;overflow-wrap:anywhere}
    @media(max-width:600px){svg text{font-size:24px}td,th{white-space:nowrap}}
    .selected{background:var(--color-selected)}
  `]
})
export class RelationshipMap {
  readonly edges=input.required<Edge[]>();
  readonly selected=input('');
  readonly pick=output<string>();
  readonly Math=Math;
  readonly visible=computed(()=>this.edges().slice(0,12));
  readonly maximum=computed(()=>Math.max(1,...this.visible().map(e=>e.commits+e.pullRequests)));
  readonly nodes=computed(()=>{
    const columns=[new Map<string,string>(),new Map<string,string>()];
    for(const e of this.visible()){ columns[0].set(e.repositoryNode,e.repository);columns[1].set(e.contributorNode,e.contributor); }
    const height=32*Math.max(columns[0].size,columns[1].size,3);
    return columns.flatMap((nodes,column)=>[...nodes].map(([id,label],i)=>({
      id,label,left:column===0,x:column===0?274:446,y:16+height*(i+.5)/nodes.size
    })));
  });
  readonly height=computed(()=>Math.max(...this.nodes().map(n=>n.y),40)+26);
  connected(e:Edge){return this.selected()===e.repositoryNode || this.selected()===e.contributorNode;}
  path(e:Edge){
    const nodes=this.nodes(), a=nodes.find(n=>n.id===e.repositoryNode)!, b=nodes.find(n=>n.id===e.contributorNode)!;
    return 'M274 '+a.y+' C360 '+a.y+' 360 '+b.y+' 446 '+b.y;
  }
}
