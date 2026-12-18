import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { RemoteBrowserService } from '../../services/remote-browser';
import { SimulationStateService } from '../../services/simulation-state';
import { Tester } from './tester';

describe('Tester top bar', () => {
  let state: SimulationStateService;
  let remote: RemoteBrowserService;
  let fixture: ReturnType<typeof TestBed.createComponent<Tester>>;
  let root: HTMLElement;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [Tester],
      providers: [provideRouter([])],
    }).compileComponents();
    state = TestBed.inject(SimulationStateService);
    remote = TestBed.inject(RemoteBrowserService);
    vi.spyOn(remote, 'acquire').mockImplementation(() => {});
    vi.spyOn(remote, 'release').mockImplementation(() => {});
    vi.spyOn(remote, 'toggleAudio').mockImplementation(() => {});
    vi.spyOn(remote, 'unlockAudio').mockImplementation(() => {});
    state.loadUrl('example.com');
    fixture = TestBed.createComponent(Tester);
    await fixture.whenStable();
    root = fixture.nativeElement;
  });

  async function flush() {
    fixture.detectChanges();
    await fixture.whenStable();
  }

  it('hides the Normal vision badge and renders the Proxy toggle button and circular remote controls in the top bar', async () => {
    const bar = root.querySelector('.ftop')!;
    expect(bar.querySelector('.tag')).toBeNull();
    expect(bar.textContent).not.toContain('Normal vision');
    expect(bar.querySelector('.rnav')).toBeNull();

    const proxyBtn = bar.querySelector<HTMLButtonElement>('button.proxy-btn')!;
    expect(proxyBtn).not.toBeNull();
    expect(proxyBtn.textContent?.trim()).toBe('Proxy: Off');
    expect(proxyBtn.getAttribute('aria-pressed')).toBe('false');

    proxyBtn.click();
    await flush();
    expect(state.viewerMode()).toBe('remote');
    expect(proxyBtn.textContent?.trim()).toBe('Proxy: On');
    expect(proxyBtn.getAttribute('aria-pressed')).toBe('true');

    const navBtns = bar.querySelectorAll<HTMLButtonElement>('.rnav button.circle-btn');
    expect(navBtns.length).toBe(4);
    const soundBtn = navBtns[3];
    soundBtn.click();
    expect(remote.toggleAudio).toHaveBeenCalled();

    proxyBtn.click();
    await flush();
    expect(state.viewerMode()).toBe('wrapper');
    expect(proxyBtn.textContent?.trim()).toBe('Proxy: Off');
    expect(bar.querySelector('.rnav')).toBeNull();
  });
});
