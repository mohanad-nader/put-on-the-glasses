import { Injectable, inject, signal } from '@angular/core';
import { API_BASE } from '../config';
import { RawEvaluation } from '../models/evaluation';
import { EvalFailure, FrameConfig, ProxyError, RemoteState, SrItem, TabInfo } from '../models/frame-messages';
import { FrameBridgeService } from './frame-bridge';
import { SimulationStateService } from './simulation-state';

export type RemoteConnectionStatus = 'idle' | 'connecting' | 'connected' | 'error';

/**
 * Manages the WebSocket connection to the backend headless Chromium session,
 * paints incoming JPEG viewport frames onto attached canvas elements, plays live
 * tab audio via Web Audio API, and forwards user pointer, wheel, and keyboard input.
 */
@Injectable({ providedIn: 'root' })
export class RemoteBrowserService {
  private readonly state = inject(SimulationStateService);
  private readonly bridge = inject(FrameBridgeService);

  readonly connectionStatus = signal<RemoteConnectionStatus>('idle');
  readonly remoteState = signal<RemoteState | null>(null);
  readonly remoteError = signal<ProxyError | null>(null);
  readonly frameSize = signal<{ w: number; h: number } | null>(null);
  readonly audioEnabled = signal(true);
  readonly audioNeedsGesture = signal(false);

  private sessionId = this.createSessionId();
  private ws: WebSocket | null = null;
  private canvases = new Set<HTMLCanvasElement>();
  private refCount = 0;
  private releaseTimer: ReturnType<typeof setTimeout> | undefined;
  private activeUrl = '';
  private viewportW = 1280;
  private viewportH = 720;

  private lastFrame: ArrayBuffer | null = null;
  private decodeInFlight = false;
  private pendingFrame: ArrayBuffer | null = null;
  private reconnectAttempts = 0;
  private reconnectTimer: ReturnType<typeof setTimeout> | undefined;

  private audioCtx: AudioContext | null = null;
  private nextAudioTime = 0;

  constructor() {
    this.bridge.registerRemoteSender((type, payload) => {
      if (type === 'config') {
        this.sendConfig(payload as FrameConfig);
      } else if (type === 'evaluate') {
        this.sendJson({ type: 'evaluate' });
      } else if (type === 'sr-focus') {
        const id = Number((payload as { id?: number } | undefined)?.id);
        if (Number.isInteger(id) && id > 0) {
          this.sendSrFocus(id);
        }
      }
    });
  }

  acquire(url: string, width: number, height: number): void {
    clearTimeout(this.releaseTimer);
    clearTimeout(this.reconnectTimer);
    this.refCount++;
    this.viewportW = Math.max(320, Math.round(width));
    this.viewportH = Math.max(360, Math.round(height));

    const trimmed = url.trim();
    const urlChanged = trimmed !== '' && trimmed !== this.activeUrl;
    this.activeUrl = trimmed;

    if (!this.ws || this.ws.readyState === WebSocket.CLOSING || this.ws.readyState === WebSocket.CLOSED) {
      this.connect();
    } else if (this.ws.readyState === WebSocket.OPEN && urlChanged) {
      this.sendOpen(true);
    }
  }

  release(): void {
    if (this.refCount > 0) {
      this.refCount--;
    }
    if (this.refCount > 0) {
      return;
    }
    // Brief grace window avoids dropping the WebSocket when toggling side-by-side mode.
    this.releaseTimer = setTimeout(() => {
      if (this.refCount === 0) {
        this.disconnect();
      }
    }, 150);
  }

  resetSession(): void {
    this.activeUrl = '';
    this.lastFrame = null;
    this.pendingFrame = null;
    this.frameSize.set(null);
    this.remoteState.set(null);
    this.remoteError.set(null);
    this.bridge.srItems.set([]);
    this.bridge.tabInfo.set(null);
    this.bridge.upstreamStatus.set(null);
    this.bridge.keyboardBlocked.set(0);
    this.bridge.setRemoteLoaded(false);
    this.stopAudio();
    this.disconnect();
    this.sessionId = this.createSessionId();
  }

  toggleAudio(): void {
    const next = !this.audioEnabled();
    this.audioEnabled.set(next);
    this.sendJson({ type: 'audio', enabled: next });
    if (next) {
      this.unlockAudio();
    } else {
      this.nextAudioTime = 0;
      this.audioNeedsGesture.set(false);
      if (this.audioCtx && this.audioCtx.state === 'running') {
        this.audioCtx.suspend().catch(() => {});
      }
    }
  }

  unlockAudio(): void {
    if (!this.audioEnabled() || typeof AudioContext === 'undefined') {
      return;
    }
    if (!this.audioCtx) {
      try {
        this.audioCtx = new AudioContext();
      } catch {
        return;
      }
    }
    if (this.audioCtx.state === 'suspended') {
      this.audioCtx
        .resume()
        .then(() => {
          if (this.audioCtx?.state === 'running') {
            this.audioNeedsGesture.set(false);
          }
        })
        .catch(() => {});
    } else if (this.audioCtx.state === 'running') {
      this.audioNeedsGesture.set(false);
    }
  }

  attachCanvas(canvas: HTMLCanvasElement): void {
    this.canvases.add(canvas);
    if (this.lastFrame) {
      this.schedulePaint(this.lastFrame);
    }
  }

  detachCanvas(canvas: HTMLCanvasElement): void {
    this.canvases.delete(canvas);
  }

  redrawLatest(): void {
    if (this.lastFrame) {
      this.schedulePaint(this.lastFrame);
    }
  }

  reconnect(): void {
    this.reconnectAttempts = 0;
    this.disconnect();
    if (this.activeUrl) {
      this.connect();
    }
  }

  navigate(url: string): void {
    this.remoteError.set(null);
    this.activeUrl = url;
    this.sendJson({ type: 'navigate', url });
  }

  goBack(): void {
    this.sendJson({ type: 'back' });
  }

  goForward(): void {
    this.sendJson({ type: 'forward' });
  }

  reload(): void {
    this.remoteError.set(null);
    this.sendJson({ type: 'reload' });
  }

  switchTab(targetId: string): void {
    this.nextAudioTime = 0;
    this.sendJson({ type: 'switchTab', targetId });
  }

  closeTab(targetId: string): void {
    this.nextAudioTime = 0;
    this.sendJson({ type: 'closeTab', targetId });
  }

  resize(width: number, height: number): void {
    const nextW = Math.max(320, Math.round(width));
    const nextH = Math.max(360, Math.round(height));
    if (nextW === this.viewportW && nextH === this.viewportH) {
      return;
    }
    this.viewportW = nextW;
    this.viewportH = nextH;
    this.sendJson({ type: 'resize', width: nextW, height: nextH });
  }

  sendConfig(config: FrameConfig): void {
    this.sendJson({ type: 'config', payload: config });
  }

  sendSrFocus(id: number): void {
    this.sendJson({ type: 'sr-focus', id });
  }

  sendMouse(
    eventType: 'mouseMoved' | 'mousePressed' | 'mouseReleased',
    x: number,
    y: number,
    button = 'left',
    clickCount = 1,
    modifiers = 0,
    buttons = 0,
  ): void {
    this.sendJson({ type: 'mouse', eventType, x, y, button, clickCount, modifiers, buttons });
  }

  sendWheel(x: number, y: number, deltaX: number, deltaY: number): void {
    this.sendJson({ type: 'wheel', x, y, deltaX, deltaY });
  }

  sendKey(eventType: 'keydown' | 'keyup', key: string, code: string, modifiers = 0): void {
    this.sendJson({ type: 'key', eventType, key, code, modifiers });
  }

  sendInsertText(text: string): void {
    if (text) {
      this.sendJson({ type: 'insertText', text });
    }
  }

  private connect(): void {
    if (typeof WebSocket === 'undefined') {
      this.connectionStatus.set('error');
      this.remoteError.set({ code: 'REMOTE_UNAVAILABLE', message: 'WebSocket is unavailable in this environment.' });
      return;
    }
    clearTimeout(this.reconnectTimer);
    this.remoteError.set(null);
    this.connectionStatus.set('connecting');

    const socket = new WebSocket(this.buildWsUrl());
    socket.binaryType = 'arraybuffer';
    this.ws = socket;

    socket.onopen = () => {
      if (this.ws !== socket) {
        socket.close();
        return;
      }
      this.reconnectAttempts = 0;
      this.connectionStatus.set('connected');
      this.sendOpen(false);
      this.sendJson({ type: 'audio', enabled: this.audioEnabled() });
    };

    socket.onmessage = (event) => {
      if (this.ws !== socket) {
        return;
      }
      if (event.data instanceof ArrayBuffer) {
        if (this.isAudioPacket(event.data)) {
          this.playAudioPacket(event.data);
        } else {
          this.lastFrame = event.data;
          this.schedulePaint(event.data);
        }
        return;
      }
      if (typeof event.data === 'string') {
        this.handleTextMessage(event.data);
      }
    };

    socket.onerror = () => {
      if (this.ws !== socket) {
        return;
      }
      this.connectionStatus.set('error');
    };

    socket.onclose = () => {
      if (this.ws !== socket) {
        return;
      }
      this.ws = null;
      if (this.refCount > 0 && this.state.viewerMode() === 'remote') {
        if (this.reconnectAttempts < 1 && !this.remoteError()) {
          this.reconnectAttempts++;
          this.connectionStatus.set('connecting');
          this.reconnectTimer = setTimeout(() => {
            if (this.refCount > 0 && this.state.viewerMode() === 'remote') {
              this.connect();
            }
          }, 600);
        } else {
          this.connectionStatus.set('error');
          if (!this.remoteError()) {
            this.remoteError.set({
              code: 'DISCONNECTED',
              message: 'Disconnected from the remote browser server. Make sure the backend is running and click Reconnect.',
            });
          }
        }
      } else {
        this.connectionStatus.set('idle');
      }
    };
  }

  private disconnect(): void {
    clearTimeout(this.reconnectTimer);
    this.stopAudio();
    const socket = this.ws;
    this.ws = null;
    if (socket) {
      socket.onopen = null;
      socket.onmessage = null;
      socket.onerror = null;
      socket.onclose = null;
      if (socket.readyState === WebSocket.OPEN || socket.readyState === WebSocket.CONNECTING) {
        socket.close();
      }
    }
    this.connectionStatus.set('idle');
  }

  private sendOpen(force: boolean): void {
    this.sendJson({
      type: 'open',
      url: this.activeUrl,
      width: this.viewportW,
      height: this.viewportH,
      config: this.state.frameConfig(),
      force,
    });
  }

  private handleTextMessage(raw: string): void {
    let msg: { type?: string; payload?: unknown };
    try {
      msg = JSON.parse(raw);
    } catch {
      return;
    }
    switch (msg.type) {
      case 'state': {
        const s = msg.payload as RemoteState;
        this.remoteState.set(s);
        if (s.sessionId) {
          this.sessionId = s.sessionId;
        }
        if (s.url && s.url !== 'about:blank') {
          this.state.currentUrl.set(s.url);
        }
        this.bridge.upstreamStatus.set(s.status ?? null);
        this.bridge.setRemoteLoaded(!s.loading && !!s.url && s.url !== 'about:blank');
        if (!s.loading) {
          this.remoteError.set(null);
        }
        break;
      }
      case 'sr-items':
        this.bridge.srItems.set((msg.payload as SrItem[]) ?? []);
        break;
      case 'taborder':
        this.bridge.tabInfo.set((msg.payload as TabInfo | null) ?? null);
        break;
      case 'eval-result':
        this.bridge.receiveEvalResult(msg.payload as RawEvaluation | EvalFailure);
        break;
      case 'error':
        this.remoteError.set(msg.payload as ProxyError);
        break;
    }
  }

  private sendJson(payload: unknown): void {
    if (this.ws && this.ws.readyState === WebSocket.OPEN) {
      this.ws.send(JSON.stringify(payload));
    }
  }

  private isAudioPacket(buf: ArrayBuffer): boolean {
    if (buf.byteLength <= 9) {
      return false;
    }
    const b = new Uint8Array(buf, 0, 4);
    return b[0] === 0x50 && b[1] === 0x4f && b[2] === 0x54 && b[3] === 0x41; // "POTA"
  }

  private playAudioPacket(buf: ArrayBuffer): void {
    if (!this.audioEnabled() || typeof AudioContext === 'undefined') {
      return;
    }
    if (!this.audioCtx) {
      try {
        this.audioCtx = new AudioContext();
      } catch {
        return;
      }
    }
    const ctx = this.audioCtx;
    if (ctx.state === 'suspended') {
      this.audioNeedsGesture.set(true);
      ctx.resume().then(() => {
        if (ctx.state === 'running') {
          this.audioNeedsGesture.set(false);
        }
      }).catch(() => {});
      return;
    }
    this.audioNeedsGesture.set(false);

    const view = new DataView(buf);
    const sampleRate = view.getUint32(4, false);
    const channels = Math.max(1, Math.min(2, view.getUint8(8)));
    const totalSamples = (buf.byteLength - 9) >> 1;
    const frames = Math.floor(totalSamples / channels);
    if (sampleRate < 8000 || sampleRate > 192000 || frames <= 0) {
      return;
    }

    const audioBuffer = ctx.createBuffer(channels, frames, sampleRate);
    for (let ch = 0; ch < channels; ch++) {
      const out = audioBuffer.getChannelData(ch);
      for (let i = 0; i < frames; i++) {
        const sampleIdx = i * channels + ch;
        out[i] = view.getInt16(9 + sampleIdx * 2, true) / 32768;
      }
    }

    const now = ctx.currentTime;
    if (this.nextAudioTime < now + 0.015) {
      this.nextAudioTime = now + 0.04;
    } else if (this.nextAudioTime > now + 0.4) {
      this.nextAudioTime = now + 0.05;
    }

    const source = ctx.createBufferSource();
    source.buffer = audioBuffer;
    source.connect(ctx.destination);
    source.start(this.nextAudioTime);
    this.nextAudioTime += audioBuffer.duration;
  }

  private stopAudio(): void {
    this.nextAudioTime = 0;
    this.audioNeedsGesture.set(false);
    const ctx = this.audioCtx;
    this.audioCtx = null;
    if (ctx) {
      ctx.close().catch(() => {});
    }
  }

  private schedulePaint(buf: ArrayBuffer): void {
    if (this.canvases.size === 0) {
      return;
    }
    if (this.decodeInFlight) {
      this.pendingFrame = buf;
      return;
    }
    this.decodeInFlight = true;
    const blob = new Blob([buf], { type: 'image/jpeg' });

    if (typeof createImageBitmap === 'function') {
      createImageBitmap(blob)
        .then((bitmap) => {
          this.frameSize.set({ w: bitmap.width, h: bitmap.height });
          this.drawToCanvases(bitmap);
          bitmap.close();
        })
        .catch(() => {})
        .finally(() => {
          this.decodeInFlight = false;
          const next = this.pendingFrame;
          this.pendingFrame = null;
          if (next) {
            this.schedulePaint(next);
          }
        });
    } else {
      const url = URL.createObjectURL(blob);
      const img = new Image();
      img.onload = () => {
        this.frameSize.set({ w: img.naturalWidth, h: img.naturalHeight });
        this.drawToCanvases(img);
        URL.revokeObjectURL(url);
        this.decodeInFlight = false;
        const next = this.pendingFrame;
        this.pendingFrame = null;
        if (next) {
          this.schedulePaint(next);
        }
      };
      img.onerror = () => {
        URL.revokeObjectURL(url);
        this.decodeInFlight = false;
      };
      img.src = url;
    }
  }

  private drawToCanvases(source: CanvasImageSource): void {
    for (const canvas of this.canvases) {
      if (canvas.width <= 0 || canvas.height <= 0) {
        continue;
      }
      const ctx = canvas.getContext('2d');
      if (ctx) {
        ctx.drawImage(source, 0, 0, canvas.width, canvas.height);
      }
    }
  }

  private buildWsUrl(): string {
    const u = new URL(API_BASE);
    u.protocol = u.protocol === 'https:' ? 'wss:' : 'ws:';
    u.pathname = '/api/remote/ws';
    u.search = `?sid=${encodeURIComponent(this.sessionId)}&w=${this.viewportW}&h=${this.viewportH}`;
    return u.toString();
  }

  private createSessionId(): string {
    if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
      return crypto.randomUUID();
    }
    return 'potg-' + Math.random().toString(36).slice(2) + Date.now().toString(36);
  }
}
