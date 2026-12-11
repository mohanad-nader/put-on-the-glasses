import { Injectable, effect, inject, signal } from '@angular/core';
import { API_BASE } from '../config';
import { ProxyError, SrItem, TabInfo } from '../models/frame-messages';
import { SimulationStateService } from './simulation-state';

/**
 * What the proxy frame is doing. 'no-report' means a page loaded but our scripts never said
 * ready (it left the proxy, or is not HTML), 'slow' means nothing arrived for a long time.
 */
export type FrameStatus = 'idle' | 'loading' | 'ready' | 'no-report' | 'slow';

/** How long a proxy page may take before the "still loading" banner appears. */
export const SLOW_MS = 15_000;
/** Grace period after the iframe's load event for our ready message to arrive. */
export const REPORT_GRACE_MS = 1_500;

@Injectable({ providedIn: 'root' })
export class FrameBridgeService {
  private readonly state = inject(SimulationStateService);
  private readonly targetOrigin = new URL(API_BASE).origin;
  private frame: HTMLIFrameElement | null = null;

  readonly srItems = signal<SrItem[]>([]);
  readonly tabInfo = signal<TabInfo | null>(null);
  readonly keyboardBlocked = signal(0);
  readonly proxyError = signal<ProxyError | null>(null);
  readonly frameStatus = signal<FrameStatus>('idle');
  /** The site's own HTTP status for the current page (403 and 503 often mean a bot check). */
  readonly upstreamStatus = signal<number | null>(null);

  private readySeen = false;
  private slowTimer: ReturnType<typeof setTimeout> | undefined;
  private reportTimer: ReturnType<typeof setTimeout> | undefined;
  private remoteSender: ((type: string, payload?: unknown) => void) | null = null;

  constructor() {
    window.addEventListener('message', (e) => this.onMessage(e));
    // every settings change goes to the frame
    effect(() => this.send('config', this.state.frameConfig()));
  }

  attach(el: HTMLIFrameElement | null): void {
    this.frame = el;
  }

  registerRemoteSender(sender: ((type: string, payload?: unknown) => void) | null): void {
    this.remoteSender = sender;
  }

  recordBlockedKey(): void {
    this.keyboardBlocked.update((n) => n + 1);
  }

  /** A new address was put into the proxy frame: start watching for its ready message. */
  expectLoad(): void {
    this.clearTimers();
    this.readySeen = false;
    this.upstreamStatus.set(null);
    this.proxyError.set(null);
    this.frameStatus.set('loading');
    this.slowTimer = setTimeout(() => {
      if (this.frameStatus() === 'loading') this.frameStatus.set('slow');
    }, SLOW_MS);
  }

  /** Wrapper mode, or no site: nothing to watch. */
  stopWatching(): void {
    this.clearTimers();
    this.frameStatus.set('idle');
  }

  /**
   * The iframe fired load. That happens for every document, ours or not, so if our scripts
   * did not report ready for it, the page is not running inside the proxy and the
   * simulations silently do nothing. Say so instead of leaving a blank or unsimulated frame.
   */
  frameLoaded(): void {
    if (this.state.viewerMode() !== 'proxy') return;
    clearTimeout(this.slowTimer);
    clearTimeout(this.reportTimer);
    if (this.readySeen) {
      this.readySeen = false;
      return;
    }
    this.reportTimer = setTimeout(() => {
      if (this.readySeen) {
        this.readySeen = false; // ready arrived just after load
        return;
      }
      if (!this.proxyError()) this.frameStatus.set('no-report');
    }, REPORT_GRACE_MS);
  }

  private clearTimers(): void {
    clearTimeout(this.slowTimer);
    clearTimeout(this.reportTimer);
  }

  send(type: string, payload?: unknown): void {
    if (this.state.viewerMode() === 'remote') {
      this.remoteSender?.(type, payload);
      return;
    }
    this.frame?.contentWindow?.postMessage({ source: 'potg', type, payload }, this.targetOrigin);
  }

  private onMessage(e: MessageEvent): void {
    if (!this.frame || e.source !== this.frame.contentWindow) return; // ignore every other window
    const m = e.data;
    if (m?.source !== 'potg') return;
    switch (m.type) {
      case 'ready': {
        this.readySeen = true;
        clearTimeout(this.slowTimer);
        this.frameStatus.set('ready');
        const status = Number(m.payload?.status);
        this.upstreamStatus.set(Number.isFinite(status) && status > 0 ? status : null);
        this.proxyError.set(null);
        this.srItems.set([]);
        this.tabInfo.set(null);
        this.keyboardBlocked.set(0);
        this.state.currentUrl.set(m.payload?.url ?? '');
        // a fresh page has forgotten the settings
        this.send('config', this.state.frameConfig());
        break;
      }
      case 'navigated':
        // a single-page app changed its route without loading a new document
        this.state.currentUrl.set(m.payload?.url ?? this.state.currentUrl());
        break;
      case 'sr-items':
        this.srItems.set(m.payload ?? []);
        break;
      case 'taborder':
        this.tabInfo.set(m.payload ?? null);
        break;
      case 'keyboard-blocked':
        this.keyboardBlocked.set(m.payload?.count ?? 0);
        break;
      case 'proxy-error':
        this.clearTimers();
        this.frameStatus.set('idle');
        this.proxyError.set(m.payload);
        break;
    }
  }
}