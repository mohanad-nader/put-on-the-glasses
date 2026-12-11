import {
  Component,
  effect,
  input,
  DestroyRef,
  ElementRef,
  afterNextRender,
  computed,
  inject,
  signal,
  untracked,
  viewChild,
} from '@angular/core';
import { DomSanitizer } from '@angular/platform-browser';
import { API_BASE } from '../../config';
import { FrameBridgeService } from '../../services/frame-bridge';
import {
  DESKTOP_FRAME_WIDTH,
  REFLOW_FRAME_WIDTH,
  SimulationStateService,
} from '../../services/simulation-state';

/**
 * Wrapper mode (level 1): the site loads in an iframe and every simulation is
 * applied to the iframe element or to layers placed in front of it.
 *
 * The frame is laid out at a fixed logical width (1280 px, or 320 px for zoom
 * and reflow) and scaled down with a CSS transform when the canvas is narrower,
 * so the site sees a desktop viewport even in a small workspace.
 */
@Component({
  selector: 'app-site-frame',
  templateUrl: './site-frame.html',
  styleUrl: './site-frame.css',
})
export class SiteFrame {
  protected readonly state = inject(SimulationStateService);
  protected readonly bridge = inject(FrameBridgeService);
  readonly simulated = input(true);
  private readonly sanitizer = inject(DomSanitizer);
  private readonly destroyRef = inject(DestroyRef);

  private readonly measureEl = viewChild.required<ElementRef<HTMLElement>>('measure');
  private readonly frameEl = viewChild<ElementRef<HTMLIFrameElement>>('siteFrame');

  private readonly available = signal({ w: 0, h: 0 });

  // Wrapper mode loads the site directly; proxy mode loads it through Spring Boot.
  protected readonly src = computed(() => {
    const url = this.state.url();
    const raw =
      this.state.viewerMode() === 'proxy'
        ? `${API_BASE}/api/proxy?_u=${encodeURIComponent(url)}`
        : url;
    return this.sanitizer.bypassSecurityTrustResourceUrl(raw);
  });

  protected readonly host = computed(() => {
    try {
      return new URL(this.state.url()).host;
    } catch {
      return this.state.url();
    }
  });

  protected readonly filter = computed(() => (this.simulated() ? this.state.frameFilter() : 'none'));

  /**
   * Chrome and Edge ignore a CSS/SVG `filter` set on an iframe that shows a
   * different site (it runs in its own process). A transparent layer in front
   * of the frame with `backdrop-filter` filters what is behind it instead and
   * works for every site. Browsers without it fall back to filtering the iframe.
   */
  protected readonly useLens =
    typeof CSS !== 'undefined' &&
    typeof CSS.supports === 'function' &&
    CSS.supports('backdrop-filter', 'url(#a)');

  protected readonly iframeFilter = computed(() => (this.useLens ? 'none' : this.filter()));
  protected readonly lensFilter = computed(() => (this.useLens ? this.filter() : 'none'));

  protected readonly logicalWidth = computed(() =>
    this.simulated() && this.state.zoomReflow() ? REFLOW_FRAME_WIDTH : DESKTOP_FRAME_WIDTH
  );

  protected readonly scale = computed(() => {
    const w = this.available().w;
    return w > 0 ? Math.min(1, w / this.logicalWidth()) : 1;
  });

  protected readonly logicalHeight = computed(() => {
    const h = this.available().h;
    return h > 0 ? Math.max(360, Math.floor(h / this.scale())) : 640;
  });

  protected readonly sizeLabel = computed(() => {
    const prefix = this.simulated() ? '' : 'original, ';
    return this.simulated() && this.state.zoomReflow()
      ? `${REFLOW_FRAME_WIDTH} px frame`
      : `${prefix}${DESKTOP_FRAME_WIDTH} px desktop frame, shown at ${Math.round(this.scale() * 100)}%`;
  });

  /** Dark ring with a clear center, driven by the "clear area" slider. */
  protected readonly tunnelMask = computed(() => {
    const edge = this.state.tunnelSize();
    return `radial-gradient(ellipse at 50% 50%, transparent ${edge * 0.6}%, rgba(8, 8, 8, 0.92) ${edge}%)`;
  });

  constructor() {
        effect(() => {
      if (this.simulated() && this.state.noMouse()) {
        this.frameEl()?.nativeElement.focus();
      }
    });
        effect(() => {
      const el = this.frameEl()?.nativeElement ?? null;
      if (this.simulated()) {
        this.bridge.attach(el);
      }
    });
    // Proxy mode: watch every address put into the frame, so a blank or slow page gets a banner.
    effect(() => {
      this.src();
      const proxied = this.state.viewerMode() === 'proxy' && this.simulated();
      untracked(() => (proxied ? this.bridge.expectLoad() : this.bridge.stopWatching()));
    });
    afterNextRender(() => {
      if (typeof ResizeObserver === 'undefined') {
        return;
      }
      const observer = new ResizeObserver(([entry]) => {
        const { width, height } = entry.contentRect;
        this.available.set({ w: Math.floor(width), h: Math.floor(height) });
      });
      observer.observe(this.measureEl().nativeElement);
      this.destroyRef.onDestroy(() => observer.disconnect());
    });
  }

  /** The site answered with an error status (403, 503...) that is usually a bot check. */
  protected readonly blockedStatus = computed(() => {
    const status = this.bridge.upstreamStatus();
    return status !== null && (status === 401 || status === 403 || status === 429 || status >= 500) ? status : null;
  });

  protected onFrameLoad(): void {
    this.bridge.frameLoaded();
  }

  /** Puts keyboard focus inside the site so Tab and arrow keys work right away. */
  protected focusSite(): void {
    this.frameEl()?.nativeElement.focus();
  }
}
