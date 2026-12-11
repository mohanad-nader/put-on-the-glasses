import { TestBed } from '@angular/core/testing';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { FrameBridgeService } from '../../services/frame-bridge';
import { RemoteBrowserService } from '../../services/remote-browser';
import { SimulationStateService } from '../../services/simulation-state';
import { SiteFrame } from './site-frame';

describe('SiteFrame (remote browser mode)', () => {
  let state: SimulationStateService;
  let bridge: FrameBridgeService;
  let remote: RemoteBrowserService;
  let fixture: ReturnType<typeof TestBed.createComponent<SiteFrame>>;
  let root: HTMLElement;

  beforeEach(async () => {
    await TestBed.configureTestingModule({ imports: [SiteFrame] }).compileComponents();
    state = TestBed.inject(SimulationStateService);
    bridge = TestBed.inject(FrameBridgeService);
    remote = TestBed.inject(RemoteBrowserService);

    vi.spyOn(remote, 'acquire').mockImplementation(() => {});
    vi.spyOn(remote, 'release').mockImplementation(() => {});
    vi.spyOn(remote, 'resize').mockImplementation(() => {});
    vi.spyOn(remote, 'sendMouse').mockImplementation(() => {});
    vi.spyOn(remote, 'sendWheel').mockImplementation(() => {});
    vi.spyOn(remote, 'sendKey').mockImplementation(() => {});
    vi.spyOn(remote, 'sendInsertText').mockImplementation(() => {});
    vi.spyOn(remote, 'toggleAudio').mockImplementation(() => {});
    vi.spyOn(remote, 'unlockAudio').mockImplementation(() => {});

    state.loadUrl('example.com');
    state.viewerMode.set('remote');
    fixture = TestBed.createComponent(SiteFrame);
    await fixture.whenStable();
    root = fixture.nativeElement;
  });

  async function flush() {
    fixture.detectChanges();
    await fixture.whenStable();
  }

  const canvas = () => root.querySelector<HTMLCanvasElement>('canvas.remote-canvas')!;

  it('renders an interactive canvas instead of an iframe in remote mode', () => {
    expect(root.querySelector('iframe')).toBeNull();
    expect(canvas()).not.toBeNull();
    expect(canvas().getAttribute('aria-label')).toContain('example.com');
    expect(remote.acquire).toHaveBeenCalled();
  });

  it('applies color blindness and low vision filters directly to the canvas', async () => {
    state.colorBlindness.set('deuteranopia');
    state.lowVision.set(true);
    await flush();
    expect(canvas().style.filter).toContain('cvd-deuteranopia');
    expect(canvas().style.filter).toContain('blur(1.6px)');
  });

  it('blocks keys and increments keyboardBlocked when noKeyboard is enabled', async () => {
    state.setNoKeyboard(true);
    await flush();
    const ev = new KeyboardEvent('keydown', { key: 'a', code: 'KeyA', cancelable: true });
    canvas().dispatchEvent(ev);
    expect(ev.defaultPrevented).toBe(true);
    expect(bridge.keyboardBlocked()).toBe(1);
    expect(remote.sendKey).not.toHaveBeenCalled();
  });

  it('forwards keyboard and mouse wheel input to RemoteBrowserService', async () => {
    const keyEv = new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', cancelable: true });
    canvas().dispatchEvent(keyEv);
    expect(remote.sendKey).toHaveBeenCalledWith('keydown', 'Enter', 'Enter', 0);

    const wheelEv = new WheelEvent('wheel', { deltaX: 0, deltaY: 120, cancelable: true });
    const origRaf = globalThis.requestAnimationFrame;
    (globalThis as unknown as { requestAnimationFrame: undefined }).requestAnimationFrame = undefined;
    try {
      canvas().dispatchEvent(wheelEv);
      expect(wheelEv.defaultPrevented).toBe(true);
      expect(remote.sendWheel).toHaveBeenCalledWith(0, 0, 0, 120);
    } finally {
      globalThis.requestAnimationFrame = origRaf;
    }
  });

  it('shows popup tab controls when OAuth/login popups open', async () => {
    remote.remoteState.set({
      sessionId: 's1',
      url: 'https://accounts.example.com/signin',
      title: 'Sign in',
      status: 200,
      loading: false,
      canGoBack: false,
      canGoForward: false,
      width: 1280,
      height: 640,
      tabs: [
        { id: 't1', url: 'https://example.com/', title: 'Home', active: false, isPopup: false },
        { id: 't2', url: 'https://accounts.example.com/signin', title: 'Sign in', active: true, isPopup: true },
      ],
      activeTabId: 't2',
    });
    await flush();
    const tabs = root.querySelectorAll('.rtabs [role="tab"]');
    expect(tabs.length).toBe(2);
    expect(tabs[1].textContent).toContain('Popup: Sign in');
    expect(root.querySelector('.rtab-close')).not.toBeNull();
  });

  it('exposes a sound mute toggle button in the remote toolbar', async () => {
    const btn = Array.from(root.querySelectorAll<HTMLButtonElement>('.rbar button')).find((b) =>
      b.textContent?.includes('Sound:'),
    );
    expect(btn).toBeTruthy();
    btn!.click();
    expect(remote.toggleAudio).toHaveBeenCalled();
  });

  it('does not show extra try-remote or try-proxy buttons below the canvas', () => {
    expect(root.querySelector('.hint button')).toBeNull();
  });
});
