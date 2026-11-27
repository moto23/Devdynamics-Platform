import { Component, computed, input, output, signal } from '@angular/core';
import { CommitTrend } from './api';

const dayMs = 86_400_000;
const shortDay = new Intl.DateTimeFormat('en', { month: 'short', day: 'numeric', timeZone: 'UTC' });
const dateKey = (value: number) => new Date(value).toISOString().slice(0, 10);
export interface Point { date: string; value: number }

@Component({
  selector: 'dd-timeline',
  template: `
    @if (chart().points.length) {
      <div class="plot">
        <svg viewBox="0 0 620 220" role="img" [attr.aria-label]="label()">
          <title>{{label()}}</title>
          <desc>{{chart().description}}</desc>
          @for (tick of chart().ticks; track tick.y) {
            <line class="grid-line" x1="40" x2="600" [attr.y1]="tick.y" [attr.y2]="tick.y" />
            <text x="29" [attr.y]="tick.y + 4" text-anchor="end">{{tick.value}}</text>
          }
          @if (showZeros()) { <path class="area" [attr.d]="chart().area" /> }
          <polyline class="trend" [class.ink-blue]="!showZeros()" [attr.points]="chart().path" />
          @for (point of chart().points; track point.date) {
            @if (point.value > 0 || !showZeros()) {
              <circle class="trend-point" [class.ink-blue]="!showZeros()" [attr.cx]="point.x" [attr.cy]="point.y" r="4">
                <title>{{point.label}}: {{point.value}}</title>
              </circle>
            }
          }
          @for (point of chart().labels; track point.date) {
            <text [attr.x]="point.x" y="211" text-anchor="middle">{{point.label}}</text>
          }
        </svg>
      </div>
    } @else { <p class="empty">No activity in this range.</p> }
  `,
})
export class Timeline {
  readonly series = input.required<Point[]>();
  readonly label = input.required<string>();
  readonly showZeros = input(true);
  readonly from = input('');
  readonly chart = computed(() => {
    const series = [...this.series()].sort((a, b) => a.date.localeCompare(b.date));
    const values = new Map(series.map(row => [row.date, row.value]));
    const last = Date.parse(series.at(-1)?.date ?? '');
    const first = Date.parse(series[0]?.date ?? '');
    const days = Math.round((last - (this.from() ? Date.parse(this.from()) : first)) / dayMs) + 1;
    const count = this.showZeros() && series.length
      ? Math.max(this.from() ? 1 : 7, Math.min(90, days)) : 0;
    const plotted = count ? Array.from({ length: count }, (_, index) => {
      const date = dateKey(last - (count - index - 1) * dayMs);
      return { date, value: values.get(date) ?? 0 };
    }) : series.slice(-90);
    const max = Math.max(1, ...plotted.map(point => point.value));
    const step = Math.max(this.showZeros() ? 1 : 0.5, Math.ceil(max / 3 * 2) / 2);
    const upper = step * 3;
    const points = plotted.map((point, index) => ({
      ...point, label: shortDay.format(new Date(point.date + 'T00:00:00Z')),
      x: plotted.length === 1 ? 320 : 54 + index * (532 / (plotted.length - 1)),
      y: 186 - point.value * (157 / upper),
    }));
    const path = points.map(point => `${point.x},${point.y}`).join(' ');
    const area = points.length ? `M ${points[0].x} 186 L ${path} L ${points.at(-1)!.x} 186 Z` : '';
    const every = Math.max(1, Math.ceil(points.length / 6));
    return {
      points, path, area,
      labels: points.filter((_, index) => index % every === 0 || index === points.length - 1),
      description: series.slice(-90).map(row => `${row.date}: ${row.value}`).join('; '),
      ticks: [0, 1, 2, 3].map(index => ({ value: index * step, y: 186 - index * (157 / 3) })),
    };
  });
}

@Component({
  selector: 'dd-heatmap',
  template: `
    @if (grid().length) {
      <div class="heatmap-period">{{period()}}</div>
      <div class="heatmap" role="group" aria-label="Daily contributions in UTC">
        <div class="heatmap-days" aria-hidden="true"><span>Mon</span><span>Wed</span><span>Fri</span></div>
        <div class="heatmap-grid">
          @for (day of grid(); track day.date) {
            @if (!day.count) {
              <span aria-hidden="true" class="heat-cell" [class.outside]="day.outside" [attr.title]="day.label"></span>
            } @else {
              <button type="button" class="heat-cell" [attr.data-level]="day.count > 1 ? 2 : 1"
                [attr.aria-label]="day.label + ', filter to this date'" [attr.title]="day.label"
                (focus)="hint.set(day.label)" (blur)="hint.set('')" (click)="daySelected.emit(day.date)"></button>
            }
          }
        </div>
      </div>
      <div class="heatmap-guide">
        <span>{{hint() || 'Daily commit count'}}</span>
        <span class="scale">Less <i></i><i></i><i></i> More</span>
      </div>
    } @else { <p class="empty">No contributions in this range.</p> }
  `,
})
export class Heatmap {
  readonly series = input.required<CommitTrend[]>();
  readonly from = input('');
  readonly to = input('');
  readonly daySelected = output<string>();
  readonly hint = signal('');
  readonly grid = computed(() => {
    const series = this.series();
    if (!series.length) return [];
    const counts = new Map(series.map(row => [row.date, row.commits]));
    const latest = new Date(Math.max(...series.map(row => Date.parse(row.date))));
    const weekday = (latest.getUTCDay() + 6) % 7;
    const end = latest.getTime() + (6 - weekday) * dayMs;
    return Array.from({ length: 56 }, (_, index) => {
      const t = end - (55 - index) * dayMs;
      const date = dateKey(t);
      const count = counts.get(date) ?? 0;
      const outside = !!((this.from() && date < this.from()) || (this.to() && date > this.to()));
      const label = outside ? `${shortDay.format(t)}: outside the selected dates`
        : `${shortDay.format(t)}: ${count} ${count === 1 ? 'commit' : 'commits'}`;
      return { date, count, outside, label };
    });
  });
  period() {
    const grid = this.grid();
    return grid.length ? `${shortDay.format(new Date(grid[0].date))} to ${shortDay.format(new Date(grid.at(-1)!.date))}` : '';
  }
}
