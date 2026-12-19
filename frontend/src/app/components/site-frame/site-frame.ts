import {
  Component,
  DestroyRef,
  ElementRef,
  afterNextRender,
  computed,
  effect,
  inject,
  input,
  signal,
  untracked,
  viewChild,
} from '@angular/core';
import { DomSanitizer } from '@angular/platform-browser';
import { API_BASE } from '../../config';
import { FrameBridgeService } from '../../services/frame-bridge';
import { RemoteBrowserService } from '../../services/remote-browser';
import {
  DESKTOP_FRAME_WIDTH,
  REFLOW_FRAME_WIDTH,
  SimulationStateService,
} from '../../services/simulation-state';

/**
 * Displays the site under test in three viewer modes:
 * - Wrapper mode (iframe direct to target site)
 * - Proxy mode (iframe served through Spring Boot HTML rewriter)
 * - Remote browser mode (interactive headless Chromium viewport streamed to a canvas)
 */
@Component({
  selector: 'app-site-frame',
  templateUrl: './site-frame.html',
  styleUrl: './site-frame.css',
})
export class SiteFrame {
  protected readonly state = inject(SimulationStateService);
  protected readonly bridge = inject(FrameBridgeService);
  protected readonly remote = inject(RemoteBrowserService);
  readonly simulated = input(true);
  private readonly sanitizer = inject(DomSanitizer);
  private readonly destroyRef = inject(DestroyRef);

  private readonly measureEl = viewChild.required<ElementRef<HTMLElement>>('measure');
  private readonly frameEl = viewChild<ElementRef<HTMLIFrameElement>>('siteFrame');
  private readonly canvasEl = viewChild<ElementRef<HTMLCanvasElement>>('remoteCanvas');
  private readonly tremorEl = viewChild<ElementRef<HTMLElement>>('tremorCursor');

  private readonly available = signal({ w: 0, h: 0 });
  protected readonly isRemote = computed(() => this.state.viewerMode() === 'remote');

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
    const active = this.isRemote() ? this.state.currentUrl() || this.state.url() : this.state.url();
    try {
      return new URL(active).host;
    } catch {
      return active;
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

  private readonly isReflow = computed(() => this.state.zoomReflow() && (this.simulated() || this.isRemote()));

  protected readonly logicalWidth = computed(() =>
    this.isReflow() ? REFLOW_FRAME_WIDTH : DESKTOP_FRAME_WIDTH
  );

  /** Desktop frames keep a standard 16:10 (1280x800) ratio so websites render with extra vertical room. */
  private readonly fixedHeight = computed(() =>
    this.isReflow() ? 0 : Math.round((this.logicalWidth() * 10) / 16)
  );

  /** Scales the frame to fit inside the viewer while preserving 16:10 desktop proportions. */
  protected readonly scale = computed(() => {
    const { w, h } = this.available();
    if (w <= 0) {
      return 1;
    }
    const lw = this.logicalWidth();
    if (this.isReflow()) {
      return Math.min(1, w / lw);
    }
    const fixed = this.fixedHeight();
    const byWidth = w / lw;
    const byHeight = fixed > 0 && h > 0 ? h / fixed : Infinity;
    return Math.min(1, byWidth, byHeight);
  });

  protected readonly logicalHeight = computed(() => {
    const fixed = this.fixedHeight();
    if (fixed > 0) {
      return fixed;
    }
    const h = this.available().h;
    if (h <= 0) {
      return 720;
    }
    return Math.min(1400, Math.max(360, Math.floor(h / this.scale())));
  });

  protected readonly sizeLabel = computed(() => {
    const prefix = this.simulated() ? '' : 'original, ';
    return this.isReflow()
      ? `${prefix}${REFLOW_FRAME_WIDTH} px frame`
      : `${prefix}${DESKTOP_FRAME_WIDTH} px desktop frame, shown at ${Math.round(this.scale() * 100)}%`;
  });

  /** Dark ring with a clear center, driven by the "clear area" slider. */
  protected readonly tunnelMask = computed(() => {
    const edge = this.state.tunnelSize();
    return `radial-gradient(ellipse at 50% 50%, transparent ${edge * 0.6}%, rgba(8, 8, 8, 0.92) ${edge}%)`;
  });

  /** The site answered with an error status (403, 503...) that is usually a bot check. */
  protected readonly blockedStatus = computed(() => {
    const status = this.bridge.upstreamStatus();
    return status !== null && (status === 401 || status === 403 || status === 429 || status >= 500) ? status : null;
  });

  protected readonly remoteStatusLabel = computed(() => {
    const conn = this.remote.connectionStatus();
    const rs = this.remote.remoteState();
    if (conn === 'connecting') return 'Connecting…';
    if (conn === 'error') return 'Disconnected';
    if (rs?.loading) return 'Loading…';
    if (conn === 'connected') return 'Live';
    return 'Idle';
  });

  private resizeTimer: ReturnType<typeof setTimeout> | undefined;
  private wheelRaf = 0;
  private pendingWheel = { x: 0, y: 0, dx: 0, dy: 0 };
  private lastMouseMoveMs = 0;
  private tremorRaf = 0;
  private tremorOriginMs = typeof performance !== 'undefined' ? performance.now() : 0;
  private pointerX = -100;
  private pointerY = -100;

  constructor() {
    effect(() => {
      if (this.simulated() && this.state.noMouse()) {
        this.focusSite();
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

    // Remote mode: attach canvas for both original and simulated frames, and handle non-passive wheel scrolling.
    effect((onCleanup) => {
      const canvas = this.canvasEl()?.nativeElement ?? null;
      if (!canvas) {
        return;
      }
      this.remote.attachCanvas(canvas);
      const wheelHandler = (e: WheelEvent) => this.onCanvasWheel(e);
      canvas.addEventListener('wheel', wheelHandler, { passive: false });
      onCleanup(() => {
        canvas.removeEventListener('wheel', wheelHandler);
        this.remote.detachCanvas(canvas);
      });
    });

    // Remote mode lifecycle: only the simulated (primary) frame owns the session connection.
    effect((onCleanup) => {
      const active = this.simulated() && this.isRemote();
      const url = this.state.url();
      if (!active || !url) {
        return;
      }
      const w = untracked(() => this.logicalWidth());
      const h = untracked(() => this.logicalHeight());
      untracked(() => this.remote.acquire(url, w, h));
      onCleanup(() => {
        this.remote.release();
      });
    });

    // Sync logical viewport dimensions (including 320px Zoom & Reflow) to the remote browser.
    effect(() => {
      const active = this.simulated() && this.isRemote() && !!this.state.url();
      const w = this.logicalWidth();
      const h = this.logicalHeight();
      if (!active) {
        return;
      }
      clearTimeout(this.resizeTimer);
      if (typeof requestAnimationFrame === 'function') {
        requestAnimationFrame(() => this.remote.redrawLatest());
      }
      this.resizeTimer = setTimeout(() => {
        this.remote.resize(w, h);
      }, 50);
    });

    // Animate the local tremor cursor overlay smoothly at 60fps in remote mode.
    effect((onCleanup) => {
      const active = this.simulated() && this.isRemote() && this.state.tremor();
      if (!active) {
        this.stopTremorLoop();
        return;
      }
      this.startTremorLoop();
      onCleanup(() => this.stopTremorLoop());
    });

    this.destroyRef.onDestroy(() => {
      clearTimeout(this.resizeTimer);
      if (this.wheelRaf && typeof cancelAnimationFrame === 'function') {
        cancelAnimationFrame(this.wheelRaf);
      }
      this.stopTremorLoop();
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

  protected onFrameLoad(): void {
    this.bridge.frameLoaded();
  }

  /** Puts keyboard focus inside the site so Tab and arrow keys work right away. */
  protected focusSite(): void {
    if (this.isRemote()) {
      this.canvasEl()?.nativeElement.focus();
    } else {
      this.frameEl()?.nativeElement.focus();
    }
  }

  protected onCanvasMouseDown(e: MouseEvent): void {
    if (this.simulated() && this.state.noMouse()) return;
    const canvas = this.canvasEl()?.nativeElement;
    if (!canvas) return;
    this.remote.unlockAudio();
    canvas.focus();
    const pt = this.displacedCoords(e, canvas);
    this.remote.sendMouse('mousePressed', pt.x, pt.y, this.buttonName(e.button), Math.max(1, e.detail || 1), this.modifiersOf(e), e.buttons);
  }

  protected onCanvasMouseUp(e: MouseEvent): void {
    if (this.simulated() && this.state.noMouse()) return;
    const canvas = this.canvasEl()?.nativeElement;
    if (!canvas) return;
    const pt = this.displacedCoords(e, canvas);
    this.remote.sendMouse('mouseReleased', pt.x, pt.y, this.buttonName(e.button), Math.max(1, e.detail || 1), this.modifiersOf(e), e.buttons);
  }

  protected onCanvasMouseMove(e: MouseEvent): void {
    if (this.simulated() && this.state.noMouse()) return;
    const canvas = this.canvasEl()?.nativeElement;
    if (!canvas) return;
    const raw = this.toCanvasCoords(e, canvas);
    this.pointerX = raw.x;
    this.pointerY = raw.y;

    const now = typeof performance !== 'undefined' ? performance.now() : Date.now();
    if (e.buttons === 0 && now - this.lastMouseMoveMs < 35) {
      return;
    }
    this.lastMouseMoveMs = now;
    const pt = this.simulated() && this.state.tremor() ? this.applyTremor(raw.x, raw.y, canvas, now) : raw;
    this.remote.sendMouse('mouseMoved', pt.x, pt.y, e.buttons ? this.buttonName(e.button) : 'none', 0, this.modifiersOf(e), e.buttons);
  }

  protected onCanvasMouseLeave(): void {
    this.pointerX = -100;
    this.pointerY = -100;
  }

  protected onCanvasKeyDown(e: KeyboardEvent): void {
    if (this.isDevToolsShortcut(e)) {
      return;
    }
    this.remote.unlockAudio();
    if (this.simulated() && this.state.noKeyboard()) {
      e.preventDefault();
      e.stopPropagation();
      this.bridge.recordBlockedKey();
      return;
    }
    // Allow native paste event to fire on Ctrl/Cmd+V so onCanvasPaste inserts real clipboard text.
    if ((e.ctrlKey || e.metaKey) && !e.altKey && e.key.toLowerCase() === 'v') {
      return;
    }
    e.preventDefault();
    e.stopPropagation();
    if ((e.ctrlKey || e.metaKey) && !e.altKey && e.key.toLowerCase() === 'r') {
      this.remote.reload();
      return;
    }
    if (e.key === 'F5') {
      this.remote.reload();
      return;
    }
    this.remote.sendKey('keydown', e.key, e.code, this.modifiersOf(e));
  }

  protected onCanvasKeyUp(e: KeyboardEvent): void {
    if (this.isDevToolsShortcut(e)) {
      return;
    }
    if (this.simulated() && this.state.noKeyboard()) {
      e.preventDefault();
      e.stopPropagation();
      return;
    }
    if ((e.ctrlKey || e.metaKey) && !e.altKey && e.key.toLowerCase() === 'v') {
      return;
    }
    e.preventDefault();
    e.stopPropagation();
    this.remote.sendKey('keyup', e.key, e.code, this.modifiersOf(e));
  }

  protected onCanvasPaste(e: ClipboardEvent): void {
    if (this.simulated() && this.state.noKeyboard()) {
      e.preventDefault();
      e.stopPropagation();
      return;
    }
    const text = e.clipboardData?.getData('text');
    if (text) {
      e.preventDefault();
      e.stopPropagation();
      this.remote.sendInsertText(text);
    }
  }

  private onCanvasWheel(e: WheelEvent): void {
    if (this.simulated() && this.state.noMouse()) {
      return;
    }
    this.remote.unlockAudio();
    e.preventDefault();
    e.stopPropagation();
    const canvas = this.canvasEl()?.nativeElement;
    if (!canvas) return;
    const pt = this.toCanvasCoords(e, canvas);
    let dx = e.deltaX;
    let dy = e.deltaY;
    if (e.deltaMode === 1) {
      dx *= 40;
      dy *= 40;
    } else if (e.deltaMode === 2) {
      dx *= canvas.height;
      dy *= canvas.height;
    }
    this.pendingWheel.x = pt.x;
    this.pendingWheel.y = pt.y;
    this.pendingWheel.dx += dx;
    this.pendingWheel.dy += dy;
    if (typeof requestAnimationFrame !== 'function') {
      this.flushWheel();
      return;
    }
    if (!this.wheelRaf) {
      this.wheelRaf = requestAnimationFrame(() => {
        this.wheelRaf = 0;
        this.flushWheel();
      });
    }
  }

  private flushWheel(): void {
    const { x, y, dx, dy } = this.pendingWheel;
    this.pendingWheel.dx = 0;
    this.pendingWheel.dy = 0;
    if (dx !== 0 || dy !== 0) {
      this.remote.sendWheel(x, y, dx, dy);
    }
  }

  private toCanvasCoords(e: MouseEvent, canvas: HTMLCanvasElement): { x: number; y: number } {
    const rect = canvas.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) {
      return { x: 0, y: 0 };
    }
    const fs = this.remote.frameSize();
    const rs = this.remote.remoteState();
    const targetW = fs && fs.w > 0 ? fs.w : rs && rs.width > 0 ? rs.width : canvas.width;
    const targetH = fs && fs.h > 0 ? fs.h : rs && rs.height > 0 ? rs.height : canvas.height;
    const x = Math.max(0, Math.min(targetW - 1, ((e.clientX - rect.left) / rect.width) * targetW));
    const y = Math.max(0, Math.min(targetH - 1, ((e.clientY - rect.top) / rect.height) * targetH));
    return { x, y };
  }

  private displacedCoords(e: MouseEvent, canvas: HTMLCanvasElement): { x: number; y: number } {
    const raw = this.toCanvasCoords(e, canvas);
    if (this.simulated() && this.state.tremor()) {
      const now = typeof performance !== 'undefined' ? performance.now() : Date.now();
      return this.applyTremor(raw.x, raw.y, canvas, now);
    }
    return raw;
  }

  private applyTremor(x: number, y: number, canvas: HTMLCanvasElement, now: number): { x: number; y: number } {
    const o = this.tremorOffset(now);
    return {
      x: Math.max(0, Math.min(canvas.width - 1, x + o.x)),
      y: Math.max(0, Math.min(canvas.height - 1, y + o.y)),
    };
  }

  private tremorOffset(now: number): { x: number; y: number } {
    const amp = Math.max(0, Math.min(30, this.state.tremorAmp()));
    const t = (now - this.tremorOriginMs) / 1000;
    return {
      x: amp * this.tremorWave(t, 0),
      y: amp * this.tremorWave(t, 2.4),
    };
  }

  private tremorWave(t: number, seed: number): number {
    return (
      (Math.sin(2 * Math.PI * 4.3 * t + seed) +
        0.6 * Math.sin(2 * Math.PI * 6.7 * t + seed * 1.7) +
        0.4 * Math.sin(2 * Math.PI * 9.1 * t + seed * 0.6)) /
      2
    );
  }

  private startTremorLoop(): void {
    if (this.tremorRaf || typeof requestAnimationFrame !== 'function') {
      return;
    }
    const tick = (now: number) => {
      const el = this.tremorEl()?.nativeElement;
      if (el && this.pointerX >= 0 && this.pointerY >= 0) {
        const o = this.tremorOffset(now);
        el.style.opacity = '1';
        el.style.transform = `translate(${this.pointerX + o.x}px, ${this.pointerY + o.y}px)`;
      } else if (el) {
        el.style.opacity = '0';
      }
      this.tremorRaf = requestAnimationFrame(tick);
    };
    this.tremorRaf = requestAnimationFrame(tick);
  }

  private stopTremorLoop(): void {
    if (this.tremorRaf && typeof cancelAnimationFrame === 'function') {
      cancelAnimationFrame(this.tremorRaf);
    }
    this.tremorRaf = 0;
  }

  private modifiersOf(e: MouseEvent | KeyboardEvent): number {
    return (e.altKey ? 1 : 0) | (e.ctrlKey ? 2 : 0) | (e.metaKey ? 4 : 0) | (e.shiftKey ? 8 : 0);
  }

  private buttonName(btn: number): string {
    if (btn === 1) return 'middle';
    if (btn === 2) return 'right';
    return 'left';
  }

  private isDevToolsShortcut(e: KeyboardEvent): boolean {
    if (e.key === 'F12') return true;
    const k = e.key.toLowerCase();
    return (e.ctrlKey || e.metaKey) && e.shiftKey && (k === 'i' || k === 'j' || k === 'c');
  }
}
