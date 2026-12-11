import { TestBed } from '@angular/core/testing';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { FrameBridgeService } from './frame-bridge';
import { RemoteBrowserService } from './remote-browser';
import { SimulationStateService } from './simulation-state';

class FakeWebSocket {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly CLOSING = 2;
  static readonly CLOSED = 3;
  static instances: FakeWebSocket[] = [];

  readonly sent: string[] = [];
  readyState = FakeWebSocket.CONNECTING;
  binaryType = 'blob';
  onopen: ((ev: Event) => void) | null = null;
  onmessage: ((ev: MessageEvent) => void) | null = null;
  onerror: ((ev: Event) => void) | null = null;
  onclose: ((ev: CloseEvent) => void) | null = null;

  constructor(public readonly url: string) {
    FakeWebSocket.instances.push(this);
  }

  send(data: string): void {
    this.sent.push(data);
  }

  close(): void {
    this.readyState = FakeWebSocket.CLOSED;
  }

  triggerOpen(): void {
    this.readyState = FakeWebSocket.OPEN;
    this.onopen?.(new Event('open'));
  }

  triggerText(payload: unknown): void {
    this.onmessage?.(new MessageEvent('message', { data: JSON.stringify(payload) }));
  }

  triggerBinary(buf: ArrayBuffer): void {
    this.onmessage?.(new MessageEvent('message', { data: buf }));
  }
}

describe('RemoteBrowserService', () => {
  const originalWs = globalThis.WebSocket;
  let remote: RemoteBrowserService;
  let bridge: FrameBridgeService;
  let state: SimulationStateService;

  beforeEach(() => {
    vi.useFakeTimers();
    FakeWebSocket.instances = [];
    (globalThis as unknown as { WebSocket: typeof WebSocket }).WebSocket =
      FakeWebSocket as unknown as typeof WebSocket;

    TestBed.configureTestingModule({});
    state = TestBed.inject(SimulationStateService);
    bridge = TestBed.inject(FrameBridgeService);
    remote = TestBed.inject(RemoteBrowserService);
  });

  afterEach(() => {
    remote.resetSession();
    (globalThis as unknown as { WebSocket: typeof WebSocket }).WebSocket = originalWs;
    vi.useRealTimers();
  });

  it('connects to /api/remote/ws and sends open with viewport and config', () => {
    state.viewerMode.set('remote');
    state.toggleScreenReader();
    remote.acquire('https://example.com/', 1280, 720);

    expect(FakeWebSocket.instances.length).toBe(1);
    const ws = FakeWebSocket.instances[0];
    expect(ws.url).toMatch(/^ws:\/\/localhost:8080\/api\/remote\/ws\?sid=.+&w=1280&h=720$/);

    ws.triggerOpen();
    expect(ws.sent.length).toBe(2);
    const openMsg = JSON.parse(ws.sent[0]);
    expect(openMsg.type).toBe('open');
    expect(openMsg.url).toBe('https://example.com/');
    expect(openMsg.width).toBe(1280);
    expect(openMsg.config.screenReader).toBe(true);
    expect(JSON.parse(ws.sent[1])).toEqual({ type: 'audio', enabled: true });
  });

  it('updates currentUrl, srItems, tabInfo, and remoteError from server messages', () => {
    state.viewerMode.set('remote');
    remote.acquire('https://example.com/', 1280, 720);
    const ws = FakeWebSocket.instances[0];
    ws.triggerOpen();

    ws.triggerText({
      type: 'state',
      payload: {
        sessionId: 's-1',
        url: 'https://example.com/login',
        title: 'Sign in',
        status: 200,
        loading: false,
        canGoBack: true,
        canGoForward: false,
        width: 1280,
        height: 720,
        tabs: [{ id: 't1', url: 'https://example.com/login', title: 'Sign in', active: true, isPopup: false }],
        activeTabId: 't1',
      },
    });
    expect(state.currentUrl()).toBe('https://example.com/login');
    expect(remote.remoteState()?.canGoBack).toBe(true);

    ws.triggerText({
      type: 'sr-items',
      payload: [{ id: 1, role: 'heading', name: 'Login', states: [], flags: [], tag: 'h1' }],
    });
    expect(bridge.srItems().length).toBe(1);

    ws.triggerText({
      type: 'taborder',
      payload: { count: 4, warnings: [] },
    });
    expect(bridge.tabInfo()?.count).toBe(4);

    ws.triggerText({
      type: 'error',
      payload: { code: 'BLOCKED_URL', message: 'Blocked' },
    });
    expect(remote.remoteError()?.code).toBe('BLOCKED_URL');
  });

  it('forwards FrameBridgeService sr-focus commands over WebSocket in remote mode', () => {
    state.viewerMode.set('remote');
    remote.acquire('https://example.com/', 1280, 720);
    const ws = FakeWebSocket.instances[0];
    ws.triggerOpen();

    bridge.send('sr-focus', { id: 7 });
    const last = JSON.parse(ws.sent[ws.sent.length - 1]);
    expect(last).toEqual({ type: 'sr-focus', id: 7 });
  });

  it('keeps the WebSocket alive across a quick release and re-acquire (side-by-side toggle)', () => {
    state.viewerMode.set('remote');
    remote.acquire('https://example.com/', 1280, 720);
    const ws = FakeWebSocket.instances[0];
    ws.triggerOpen();

    remote.release();
    vi.advanceTimersByTime(50);
    remote.acquire('https://example.com/', 1280, 720);
    vi.advanceTimersByTime(200);

    expect(ws.readyState).toBe(FakeWebSocket.OPEN);
    expect(FakeWebSocket.instances.length).toBe(1);
  });

  it('toggles audio and decodes POTA PCM packets via AudioContext', () => {
    const started: number[] = [];
    const origAudioCtx = (globalThis as unknown as { AudioContext?: unknown }).AudioContext;
    (globalThis as unknown as { AudioContext: unknown }).AudioContext = class {
      state = 'running';
      currentTime = 0;
      destination = {};
      createBuffer(channels: number, frames: number, sampleRate: number) {
        const data = new Float32Array(frames);
        return {
          duration: frames / sampleRate,
          getChannelData: () => data,
        };
      }
      createBufferSource() {
        return {
          buffer: null,
          connect: () => {},
          start: (when: number) => started.push(when),
        };
      }
      suspend() {
        this.state = 'suspended';
        return Promise.resolve();
      }
      resume() {
        this.state = 'running';
        return Promise.resolve();
      }
      close() {
        return Promise.resolve();
      }
    };

    try {
      state.viewerMode.set('remote');
      remote.acquire('https://example.com/', 1280, 720);
      const ws = FakeWebSocket.instances[0];
      ws.triggerOpen();

      // Build a 9-byte POTA header + 4 mono Int16 samples
      const buf = new ArrayBuffer(9 + 8);
      const view = new DataView(buf);
      view.setUint8(0, 0x50);
      view.setUint8(1, 0x4f);
      view.setUint8(2, 0x54);
      view.setUint8(3, 0x41);
      view.setUint32(4, 48000, false);
      view.setUint8(8, 1);
      view.setInt16(9, 16384, true);

      ws.triggerBinary(buf);
      expect(started.length).toBe(1);

      remote.toggleAudio();
      expect(remote.audioEnabled()).toBe(false);
      expect(JSON.parse(ws.sent[ws.sent.length - 1])).toEqual({ type: 'audio', enabled: false });
    } finally {
      (globalThis as unknown as { AudioContext?: unknown }).AudioContext = origAudioCtx;
    }
  });
});
