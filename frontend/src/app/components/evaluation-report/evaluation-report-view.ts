import { DatePipe } from '@angular/common';
import { Component, computed, input } from '@angular/core';
import { EvaluationReport, Impact, Issue } from '../../models/evaluation';
import { MANUAL_CHECKS, SCORE_NOTE, reportToMarkdown } from '../../services/evaluation-report';

/** Shows an EvaluationReport: score, sub-scores, quick wins, issues, manual review, downloads. */
@Component({
  selector: 'app-evaluation-report',
  imports: [DatePipe],
  templateUrl: './evaluation-report-view.html',
  styleUrl: './evaluation-report-view.css',
})
export class EvaluationReportView {
  readonly report = input.required<EvaluationReport>();

  protected readonly manualChecks = MANUAL_CHECKS;
  protected readonly note = SCORE_NOTE;

  protected readonly finished = computed(() => {
    const t = Date.parse(this.report().finishedAt);
    return Number.isNaN(t) ? null : new Date(t);
  });

  protected readonly impactLabel: Record<Impact, string> = {
    critical: 'Critical',
    serious: 'Serious',
    moderate: 'Moderate',
    minor: 'Minor',
  };

  protected gainText(issue: Issue): string {
    return issue.gain > 0 ? `+${issue.gain} points if fixed` : 'under 0.1 points';
  }

  /** The advice for an issue: the message of its first element, which axe writes as "Fix any of the following". */
  protected fixOf(issue: Issue): string {
    return issue.nodes.find((n) => n.message)?.message ?? issue.description;
  }

  protected downloadMarkdown(): void {
    this.download(reportToMarkdown(this.report()), 'text/markdown', 'md');
  }

  protected downloadJson(): void {
    this.download(JSON.stringify(this.report(), null, 2), 'application/json', 'json');
  }

  private download(text: string, type: string, extension: string): void {
    let host = 'site';
    try {
      host = new URL(this.report().url).hostname.replace(/[^a-z0-9.-]/gi, '-');
    } catch {
      // keep the generic name
    }
    const url = URL.createObjectURL(new Blob([text], { type: `${type};charset=utf-8` }));
    const a = document.createElement('a');
    a.href = url;
    a.download = `accessibility-report-${host}.${extension}`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1_000);
  }
}
