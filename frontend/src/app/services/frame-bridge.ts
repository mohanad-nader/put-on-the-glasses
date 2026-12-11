import { Injectable, effect, inject, signal } from '@angular/core';
import { API_BASE } from '../config';
import { RawEvaluation } from '../models/evaluation';
import { EvalFailure, ProxyError, SrItem, TabInfo } from '../models/frame-messages';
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
/** How long the evaluation may take before it is reported as failed. */
export const EVAL_TIMEOUT_MS = 60_000;

export type EvalStatus = 'idle' | 'running' | 'done' | 'error';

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

  // Evaluation: the raw findings of the page, turned into a report by evaluation-report.ts
  readonly evalStatus = signal<EvalStatus>('idle');
  readonly evalResult = signal<RawEvaluation | null>(null);
  readonly evalError = signal<string | null>(null);

  private remoteLoaded = false; // remote browser: the current page has finished loading
  private evalPending = false; // asked to evaluate, waiting for the proxy page to be ready
  private evalTimer: ReturnType<typeof setTimeout> | undefined;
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

  /** The remote browser reports whether its current page has finished loading (see RemoteBrowserService). */
  setRemoteLoaded(loaded: boolean): void {
    this.remoteLoaded = loaded;
    if (loaded && this.evalPending && this.state.viewerMode() === 'remote') {
      this.evalPending = false;
      this.send('evaluate');
    }
  }

  /** The result of an evaluation, from the iframe (postMessage) or from the remote browser (WebSocket). */
  receiveEvalResult(payload: RawEvaluation | EvalFailure | null | undefined): void {
    this.onEvalResult(payload);
  }

  /**
   * Asks the page to check itself. The check needs to look inside the page, so Proxy mode
   * (the remote browser) is switched on when it is off; the request is sent as soon as the page is loaded.
   */
  evaluate(): void {
    clearTimeout(this.evalTimer);
    this.evalError.set(null);
    this.evalStatus.set('running');
    this.evalTimer = setTimeout(
      () => this.failEvaluation('The check took too long. The page may still be loading, try again.'),
      EVAL_TIMEOUT_MS
    );
    const mode = this.state.viewerMode();
    if (mode === 'wrapper') {
      this.evalPending = true;
      this.state.viewerMode.set('remote');
    } else if (mode === 'remote') {
      if (this.remoteLoaded) this.send('evaluate');
      else this.evalPending = true;
    } else if (this.frameStatus() === 'ready') {
      this.send('evaluate');
    } else {
      this.evalPending = true;
    }
  }

  /** A different site was chosen: the old report no longer describes what is on screen. */
  resetEvaluation(): void {
    clearTimeout(this.evalTimer);
    this.evalPending = false;
    this.evalResult.set(null);
    this.evalError.set(null);
    this.evalStatus.set('idle');
  }

  private failEvaluation(message: string): void {
    clearTimeout(this.evalTimer);
    this.evalPending = false;
    this.evalError.set(message);
    this.evalStatus.set('error');
  }

  private onEvalResult(payload: RawEvaluation | EvalFailure | null | undefined): void {
    if (this.evalStatus() !== 'running') return; // nobody asked, or it already timed out
    if (payload && 'error' in payload && payload.error) {
      this.failEvaluation(String(payload.error));
    } else if (payload && 'rules' in payload && Array.isArray(payload.rules)) {
      clearTimeout(this.evalTimer);
      this.evalResult.set(payload);
      this.evalStatus.set('done');
    } else {
      this.failEvaluation('The page sent a result that could not be read.');
    }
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
        if (this.evalPending) {
          this.evalPending = false;
          this.send('evaluate');
        } else if (this.evalStatus() === 'running') {
          this.failEvaluation('The page was reloaded while it was being checked. Try again.');
        }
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
      case 'eval-result':
        this.receiveEvalResult(m.payload);
        break;
      case 'proxy-error':
        this.clearTimers();
        if (this.evalStatus() === 'running') this.failEvaluation('The page could not be loaded, so it was not checked.');
        this.frameStatus.set('idle');
        this.proxyError.set(m.payload);
        break;
    }
  }
}