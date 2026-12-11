import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { beforeEach, describe, expect, it } from 'vitest';
import { SimulationStateService } from '../../services/simulation-state';
import { Tester } from './tester';

describe('Tester top bar', () => {
  let state: SimulationStateService;
  let fixture: ReturnType<typeof TestBed.createComponent<Tester>>;
  let root: HTMLElement;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [Tester],
      providers: [provideRouter([])],
    }).compileComponents();
    state = TestBed.inject(SimulationStateService);
    fixture = TestBed.createComponent(Tester);
    await fixture.whenStable();
    root = fixture.nativeElement;
  });

  async function flush() {
    fixture.detectChanges();
    await fixture.whenStable();
  }

  it('hides the Normal vision badge and renders the Proxy toggle button in the top bar', async () => {
    const bar = root.querySelector('.ftop')!;
    expect(bar.querySelector('.tag')).toBeNull();
    expect(bar.textContent).not.toContain('Normal vision');

    const proxyBtn = bar.querySelector<HTMLButtonElement>('button.proxy-btn')!;
    expect(proxyBtn).not.toBeNull();
    expect(proxyBtn.textContent?.trim()).toBe('Proxy: Off');
    expect(proxyBtn.getAttribute('aria-pressed')).toBe('false');

    proxyBtn.click();
    await flush();
    expect(state.viewerMode()).toBe('remote');
    expect(proxyBtn.textContent?.trim()).toBe('Proxy: On');
    expect(proxyBtn.getAttribute('aria-pressed')).toBe('true');

    proxyBtn.click();
    await flush();
    expect(state.viewerMode()).toBe('wrapper');
    expect(proxyBtn.textContent?.trim()).toBe('Proxy: Off');
  });
});
