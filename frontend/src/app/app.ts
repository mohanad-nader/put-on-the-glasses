import { Component, ElementRef, inject, viewChild } from '@angular/core';
import { toSignal } from '@angular/core/rxjs-interop';
import { NavigationEnd, Router, RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { filter, map } from 'rxjs';
import { SvgDefs } from './components/svg-defs/svg-defs';

@Component({
  imports: [RouterOutlet, RouterLink, RouterLinkActive, SvgDefs],
  selector: 'app-root',
  styleUrl: './app.css',
  templateUrl: './app.html',
})
export class App {
  private readonly router = inject(Router);

  // The tester page is wider, so the header uses the same width there
  protected readonly onTester = toSignal(
    this.router.events.pipe(
      filter((e) => e instanceof NavigationEnd),
      map(() => this.router.url.startsWith('/tester')),
    ),
    { initialValue: this.router.url.startsWith('/tester') },
  );

  private readonly main = viewChild.required<ElementRef<HTMLElement>>('main');

  /**
   * Skip link. A plain "#main" href would resolve against <base href="/">
   * and reload the home page, so focus is moved by hand instead.
   */
  protected skipToMain(event: Event): void {
    event.preventDefault();
    this.main().nativeElement.focus();
  }
}
