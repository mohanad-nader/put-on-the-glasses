import { TestBed } from '@angular/core/testing';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { FrameBridgeService, REPORT_GRACE_MS, SLOW_MS } from './frame-bridge';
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
});
