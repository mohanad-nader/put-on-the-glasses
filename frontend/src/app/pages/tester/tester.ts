import { Component, computed, inject } from '@angular/core';
import { ActivatedRoute, Router } from '@angular/router';
import { EvaluationReportView } from '../../components/evaluation-report/evaluation-report-view';
import { SimulationPanel } from '../../components/simulation-panel/simulation-panel';
import { SiteFrame } from '../../components/site-frame/site-frame';
import { UrlForm } from '../../components/url-form/url-form';
import { buildReport } from '../../services/evaluation-report';
import { FrameBridgeService } from '../../services/frame-bridge';
import { SimulationStateService } from '../../services/simulation-state';
import { RemoteBrowserService } from '../../services/remote-browser';

@Component({
  selector: 'app-tester',
  imports: [EvaluationReportView, SiteFrame, SimulationPanel, UrlForm],
  templateUrl: './tester.html',
  styleUrl: './tester.css',
})
export class Tester {
  protected readonly state = inject(SimulationStateService);
  protected readonly remote = inject(RemoteBrowserService);
  protected readonly bridge = inject(FrameBridgeService);
  private readonly router = inject(Router);

  // The page sends raw findings, the score is calculated here
  protected readonly report = computed(() => {
    const raw = this.bridge.evalResult();
    return raw ? buildReport(raw) : null;
  });

  constructor() {
    // Keeps the site after a page refresh or when a link is shared.
    const fromLink = inject(ActivatedRoute).snapshot.queryParamMap.get('url');
    if (fromLink && !this.state.url()) {
      this.state.loadUrl(fromLink);
    }
  }

  protected onSiteChosen(): void {
    this.bridge.resetEvaluation();
    this.router.navigate([], { queryParams: { url: this.state.url() }, replaceUrl: true });
  }

  protected toggleProxy(): void {
    this.state.toggleProxy();
    if (this.state.viewerMode() === 'remote') {
      this.remote.unlockAudio();
    }
  }

  protected onSoundClick(): void {
    if (this.remote.audioNeedsGesture() && this.remote.audioEnabled()) {
      this.remote.unlockAudio();
    } else {
      this.remote.toggleAudio();
    }
  }

  protected onTesterPointerDown(): void {
    if (this.state.viewerMode() === 'remote' && this.remote.audioEnabled()) {
      this.remote.unlockAudio();
    }
  }

  protected resetAll(): void {
    this.state.reset();
    this.bridge.resetEvaluation();
  }

  protected changeSite(): void {
    this.remote.resetSession();
    this.bridge.resetEvaluation();
    this.state.clearUrl();
    this.router.navigate([], { queryParams: {}, replaceUrl: true });
  }

  protected evaluate(): void {
    this.bridge.evaluate();
    // Bring the results into view once they have rendered.
    setTimeout(() => document.getElementById('evaluation')?.scrollIntoView({ behavior: 'smooth', block: 'start' }), 50);
  }
}
