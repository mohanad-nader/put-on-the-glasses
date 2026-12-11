import { TestBed } from '@angular/core/testing';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { EVAL_TIMEOUT_MS, FrameBridgeService, REPORT_GRACE_MS, SLOW_MS } from './frame-bridge';
import { SimulationStateService } from './simulation-state';

describe('FrameBridgeService', () => {
  let bridge: FrameBridgeService;
  let state: SimulationStateService;
  let iframe: HTMLIFrameElement;

  const fromFrame = (type: string, payload?: unknown, source: MessageEventSource | null = iframe.contentWindow) =>
    window.dispatchEvent(
      new MessageEvent('message', { data: { source: 'potg', type, payload }, source })
    );

  beforeEach(() => {
    bridge = TestBed.inject(FrameBridgeService);
    state = TestBed.inject(SimulationStateService);
    iframe = document.createElement('iframe');
    document.body.appendChild(iframe);
    bridge.attach(iframe);
  });

  afterEach(() => {
    bridge.attach(null);
    iframe.remove();
  });

  it('stores screen-reader items sent by the frame', () => {
    const items = [{ id: 1, role: 'heading', name: 'Hi', states: [], flags: [], tag: 'h1' }];
    fromFrame('sr-items', items);
    expect(bridge.srItems()).toEqual(items);
  });

  it('ignores messages from another window', () => {
    fromFrame('sr-items', [{ id: 1 }], window);
    expect(bridge.srItems()).toEqual([]);
  });

  it('ready resets the signals and updates the current URL', () => {
    fromFrame('keyboard-blocked', { count: 5 });
    fromFrame('ready', { url: 'https://example.com/x' });
    expect(bridge.keyboardBlocked()).toBe(0);
    expect(bridge.srItems()).toEqual([]);
    expect(state.currentUrl()).toBe('https://example.com/x');
  });

  it('proxy-error fills proxyError', () => {
    fromFrame('proxy-error', { code: 'BLOCKED_URL', message: 'blocked' });
    expect(bridge.proxyError()?.code).toBe('BLOCKED_URL');
  });

  describe('watching the proxy frame', () => {
    beforeEach(() => {
      vi.useFakeTimers();
      state.viewerMode.set('proxy');
    });

    afterEach(() => {
      vi.useRealTimers();
    });

    it('ready moves loading to ready and keeps the site status', () => {
      bridge.expectLoad();
      expect(bridge.frameStatus()).toBe('loading');
      fromFrame('ready', { url: 'https://example.com/', status: 403 });
      expect(bridge.frameStatus()).toBe('ready');
      expect(bridge.upstreamStatus()).toBe(403);
    });

    it('a page that never answers becomes slow', () => {
      bridge.expectLoad();
      vi.advanceTimersByTime(SLOW_MS + 1);
      expect(bridge.frameStatus()).toBe('slow');
    });

    it('a document that loads without our ready message becomes no-report', () => {
      bridge.expectLoad();
      bridge.frameLoaded();
      vi.advanceTimersByTime(REPORT_GRACE_MS + 1);
      expect(bridge.frameStatus()).toBe('no-report');
    });

    it('ready before the load event is not reported as no-report', () => {
      bridge.expectLoad();
      fromFrame('ready', { url: 'https://example.com/' });
      bridge.frameLoaded();
      vi.advanceTimersByTime(REPORT_GRACE_MS + 1);
      expect(bridge.frameStatus()).toBe('ready');
    });

    it('a proxy error is not overwritten by no-report', () => {
      bridge.expectLoad();
      fromFrame('proxy-error', { code: 'TIMEOUT', message: 'slow' });
      bridge.frameLoaded();
      vi.advanceTimersByTime(REPORT_GRACE_MS + 1);
      expect(bridge.frameStatus()).toBe('idle');
      expect(bridge.proxyError()?.code).toBe('TIMEOUT');
    });

    it('wrapper mode is never watched', () => {
      state.viewerMode.set('wrapper');
      bridge.frameLoaded();
      vi.advanceTimersByTime(REPORT_GRACE_MS + 1);
      expect(bridge.frameStatus()).toBe('idle');
    });

    it('navigated updates the current URL without a new page load', () => {
      fromFrame('navigated', { url: 'https://example.com/questions/2' });
      expect(state.currentUrl()).toBe('https://example.com/questions/2');
    });
  });

  describe('evaluation', () => {
    let posted: { mock: { calls: unknown[][] }; mockClear(): void };
    const result = { url: 'https://example.com/', title: 'T', axeVersion: '4', finishedAt: 'now', rules: [] };
    const sentTypes = () => posted.mock.calls.map((c) => (c[0] as { type: string }).type);

    beforeEach(() => {
      vi.useFakeTimers();
      posted = vi.spyOn(iframe.contentWindow as Window, 'postMessage');
    });

    afterEach(() => {
      vi.useRealTimers();
    });

    it('asks a ready proxy page right away', () => {
      state.viewerMode.set('proxy');
      fromFrame('ready', { url: 'https://example.com/' });
      posted.mockClear();
      bridge.evaluate();
      expect(bridge.evalStatus()).toBe('running');
      expect(sentTypes()).toContain('evaluate');
    });

    it('switches Proxy mode on and asks once the remote page has loaded', () => {
      const sent: string[] = [];
      bridge.registerRemoteSender((type) => sent.push(type));
      state.viewerMode.set('wrapper');
      bridge.evaluate();
      expect(state.viewerMode()).toBe('remote');
      expect(sent).not.toContain('evaluate');
      bridge.setRemoteLoaded(true);
      expect(sent).toContain('evaluate');
      expect(bridge.evalStatus()).toBe('running');
    });

    it('asks a loaded remote page right away and takes its result', () => {
      const sent: string[] = [];
      bridge.registerRemoteSender((type) => sent.push(type));
      state.viewerMode.set('remote');
      bridge.setRemoteLoaded(true);
      bridge.evaluate();
      expect(sent).toEqual(['evaluate']);
      bridge.receiveEvalResult(result);
      expect(bridge.evalStatus()).toBe('done');
    });

    it('waits while the remote page is still loading', () => {
      const sent: string[] = [];
      bridge.registerRemoteSender((type) => sent.push(type));
      state.viewerMode.set('remote');
      bridge.setRemoteLoaded(false);
      bridge.evaluate();
      expect(sent).toEqual([]);
      bridge.setRemoteLoaded(true);
      expect(sent).toEqual(['evaluate']);
    });

    it('stores the result of the page', () => {
      state.viewerMode.set('proxy');
      fromFrame('ready', { url: 'https://example.com/' });
      bridge.evaluate();
      fromFrame('eval-result', result);
      expect(bridge.evalStatus()).toBe('done');
      expect(bridge.evalResult()).toEqual(result);
    });

    it('shows the error the page reports', () => {
      state.viewerMode.set('proxy');
      fromFrame('ready', { url: 'https://example.com/' });
      bridge.evaluate();
      fromFrame('eval-result', { error: 'axe-core could not be loaded' });
      expect(bridge.evalStatus()).toBe('error');
      expect(bridge.evalError()).toBe('axe-core could not be loaded');
    });

    it('rejects a result that has no rules', () => {
      state.viewerMode.set('proxy');
      fromFrame('ready', { url: 'https://example.com/' });
      bridge.evaluate();
      fromFrame('eval-result', { nonsense: true });
      expect(bridge.evalStatus()).toBe('error');
    });

    it('ignores a result nobody asked for', () => {
      fromFrame('eval-result', result);
      expect(bridge.evalStatus()).toBe('idle');
      expect(bridge.evalResult()).toBeNull();
    });

    it('gives up after the time limit', () => {
      state.viewerMode.set('proxy');
      fromFrame('ready', { url: 'https://example.com/' });
      bridge.evaluate();
      vi.advanceTimersByTime(EVAL_TIMEOUT_MS + 1);
      expect(bridge.evalStatus()).toBe('error');
    });

    it('reports a page that reloads during the check', () => {
      state.viewerMode.set('proxy');
      fromFrame('ready', { url: 'https://example.com/' });
      bridge.evaluate();
      fromFrame('ready', { url: 'https://example.com/other' });
      expect(bridge.evalStatus()).toBe('error');
    });
  });
});
