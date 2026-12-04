import { AfterViewInit, Component, ElementRef, OnDestroy, ViewChild, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import type LocomotiveScroll from 'locomotive-scroll';
import type { mountFlow } from './flow-scene';
import { Icon } from './icon';
import { ThemeButton } from './theme';

@Component({
  selector: 'dd-landing',
  imports: [RouterLink, ThemeButton, Icon],
  templateUrl: './landing.html',
  styleUrl: './landing.css',
})
export class Landing implements AfterViewInit, OnDestroy {
  @ViewChild('field', { static: true }) field!: ElementRef<HTMLCanvasElement>;
  @ViewChild('story', { static: true }) story!: ElementRef<HTMLElement>;
  @ViewChild('poster', { static: true }) poster!: ElementRef<HTMLImageElement>;
  private posterPainted = false;
  readonly instruments = [
    { path: 'commits', name: 'Activity atlas', detail: 'Explore daily commit patterns.' },
    { path: 'contributors', name: 'Contributor constellation', detail: 'Trace participation across repositories.' },
    { path: 'pulls', name: 'PR intelligence', detail: 'Follow the lifecycle of a change.' },
  ];
  readonly ready = signal(false);
  readonly paused = signal(false);
  private readonly motion = matchMedia('(prefers-reduced-motion: reduce)');
  private readonly events = new AbortController();
  private scene?: ReturnType<typeof mountFlow>;
  private scroll?: LocomotiveScroll;
  private observer?: IntersectionObserver;
  private visible = false;
  private unavailable = false;
  private loading = false;
  private scheduled?: number;
  private reveal?: { stop(): void };

  ngAfterViewInit() {
    const canvas = this.field.nativeElement;
    const options = { signal: this.events.signal };
    this.motion.addEventListener('change', () => {
      if (this.motion.matches) {
        this.releaseScene();
        this.scroll?.destroy();
        this.scroll = undefined;
        this.reveal?.stop();
      } else {
        void this.setupStory();
      }
      this.updateScene();
    }, options);
    document.addEventListener('visibilitychange', () => this.updateScene(), options);
    canvas.addEventListener('webglcontextlost', event => {
      event.preventDefault();
      this.unavailable = true;
      this.releaseScene();
    }, options);
    canvas.addEventListener('webglcontextrestored', () => {
      this.unavailable = false;
      this.paused.set(false);
      this.updateScene();
    }, options);
    this.observer = new IntersectionObserver(([entry]) => {
      this.visible = entry.isIntersecting;
      this.updateScene();
    });
    this.observer.observe(canvas);
    // Decode and present the SVG before compiling shaders on the main thread.
    void this.poster.nativeElement.decode().catch(() => undefined).then(() => {
      if (this.events.signal.aborted) return;
      requestAnimationFrame(() => {
        this.posterPainted = true;
        this.updateScene();
      });
    });
    void this.setupStory();
  }

  private async setupStory() {
    if (this.motion.matches || !matchMedia('(pointer:fine)').matches) return;
    try {
      const { default: Scroll } = await import('locomotive-scroll');
      if (this.events.signal.aborted || this.motion.matches || this.scroll) return;
      // Lenis reports native scroll progress. No smoothing or second animation ticker.
      this.scroll = new Scroll({
        autoStart: false,
        lenisOptions: { smoothWheel: false },
        scrollCallback: ({ progress }) => this.story.nativeElement.style.setProperty('--reading', String(progress)),
      });
    } catch { /* Native anchors and reading order work independently of the optional chunk. */ }
  }

  private canAnimate() {
    return this.posterPainted && this.visible && !document.hidden && !this.motion.matches && !this.unavailable &&
      !this.paused() && !this.events.signal.aborted;
  }

  private updateScene() {
    const active = this.canAnimate();
    if (this.scene) {
      this.scene.play(active);
    } else if (active && !this.loading && this.scheduled === undefined) {
      // Let the static plate and the immediately usable CTA paint first.
      this.scheduled = requestAnimationFrame(() => {
        this.scheduled = undefined;
        if (this.canAnimate()) void this.loadScene();
      });
    }
  }

  private async loadScene() {
    this.loading = true;
    try {
      const { mountFlow } = await import('./flow-scene');
      if (!this.canAnimate()) return;
      this.scene = mountFlow(this.field.nativeElement);
      this.ready.set(true);
      this.scene.play(true);
    } catch {
      this.unavailable = true;
    } finally {
      this.loading = false;
    }
  }

  async previewLink(element: HTMLElement) {
    if (this.motion.matches) return;
    try {
      const { animate } = await import('motion/mini');
      if (this.motion.matches || !element.isConnected || this.events.signal.aborted) return;
      this.reveal?.stop();
      this.reveal = animate(element, { transform: ['translateX(-4px)', 'translateX(0)'] }, { duration: .24 });
    } catch { /* Focus and hover also have static CSS feedback. */ }
  }

  point(event: PointerEvent) {
    const rect = this.field.nativeElement.getBoundingClientRect();
    this.scene?.point(2 * (event.clientX - rect.left) / rect.width - 1);
  }

  toggle() {
    this.paused.update(paused => !paused);
    this.updateScene();
  }

  private releaseScene() {
    if (this.scheduled !== undefined) cancelAnimationFrame(this.scheduled);
    this.scheduled = undefined;
    this.scene?.dispose();
    this.scene = undefined;
    this.ready.set(false);
  }

  ngOnDestroy() {
    this.events.abort();
    this.observer?.disconnect();
    this.releaseScene();
    this.scroll?.destroy();
    this.reveal?.stop();
  }
}
