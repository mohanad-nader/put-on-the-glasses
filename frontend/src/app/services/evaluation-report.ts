import {
  Band,
  Criterion,
  EvaluationReport,
  Impact,
  Issue,
  Principle,
  RawEvaluation,
  RawRule,
  ReviewItem,
  SubScore,
} from '../models/evaluation';

/** How much a check counts towards the score, by impact. */
export const WEIGHTS: Record<Impact, number> = { critical: 10, serious: 7, moderate: 3, minor: 1 };

export const QUICK_WIN_COUNT = 5;

export const PRINCIPLES: { id: Principle; label: string }[] = [
  { id: 'perceivable', label: 'Perceivable' },
  { id: 'operable', label: 'Operable' },
  { id: 'understandable', label: 'Understandable' },
  { id: 'robust', label: 'Robust' },
  { id: 'metadata', label: 'Metadata' },
];

/** Names of the WCAG 2.2 success criteria that the checks refer to. */
const CRITERIA: Record<string, string> = {
  '1.1.1': 'Non-text Content',
  '1.2.1': 'Audio-only and Video-only (Prerecorded)',
  '1.2.2': 'Captions (Prerecorded)',
  '1.2.3': 'Audio Description or Media Alternative (Prerecorded)',
  '1.2.4': 'Captions (Live)',
  '1.2.5': 'Audio Description (Prerecorded)',
  '1.3.1': 'Info and Relationships',
  '1.3.2': 'Meaningful Sequence',
  '1.3.3': 'Sensory Characteristics',
  '1.3.4': 'Orientation',
  '1.3.5': 'Identify Input Purpose',
  '1.4.1': 'Use of Color',
  '1.4.2': 'Audio Control',
  '1.4.3': 'Contrast (Minimum)',
  '1.4.4': 'Resize Text',
  '1.4.5': 'Images of Text',
  '1.4.10': 'Reflow',
  '1.4.11': 'Non-text Contrast',
  '1.4.12': 'Text Spacing',
  '1.4.13': 'Content on Hover or Focus',
  '2.1.1': 'Keyboard',
  '2.1.2': 'No Keyboard Trap',
  '2.1.4': 'Character Key Shortcuts',
  '2.2.1': 'Timing Adjustable',
  '2.2.2': 'Pause, Stop, Hide',
  '2.3.1': 'Three Flashes or Below Threshold',
  '2.4.1': 'Bypass Blocks',
  '2.4.2': 'Page Titled',
  '2.4.3': 'Focus Order',
  '2.4.4': 'Link Purpose (In Context)',
  '2.4.5': 'Multiple Ways',
  '2.4.6': 'Headings and Labels',
  '2.4.7': 'Focus Visible',
  '2.4.11': 'Focus Not Obscured (Minimum)',
  '2.5.1': 'Pointer Gestures',
  '2.5.2': 'Pointer Cancellation',
  '2.5.3': 'Label in Name',
  '2.5.4': 'Motion Actuation',
  '2.5.7': 'Dragging Movements',
  '2.5.8': 'Target Size (Minimum)',
  '3.1.1': 'Language of Page',
  '3.1.2': 'Language of Parts',
  '3.2.1': 'On Focus',
  '3.2.2': 'On Input',
  '3.2.3': 'Consistent Navigation',
  '3.2.4': 'Consistent Identification',
  '3.2.6': 'Consistent Help',
  '3.3.1': 'Error Identification',
  '3.3.2': 'Labels or Instructions',
  '3.3.3': 'Error Suggestion',
  '3.3.4': 'Error Prevention (Legal, Financial, Data)',
  '3.3.7': 'Redundant Entry',
  '3.3.8': 'Accessible Authentication (Minimum)',
  '4.1.1': 'Parsing (obsolete in WCAG 2.2)',
  '4.1.2': 'Name, Role, Value',
  '4.1.3': 'Status Messages',
};

const PRINCIPLE_BY_DIGIT: Record<string, Principle> = {
  '1': 'perceivable',
  '2': 'operable',
  '3': 'understandable',
  '4': 'robust',
};

/** Checks about the page as a whole (title, language, landmarks, viewport) go to the Metadata sub-score. */
const METADATA_RULES = new Set([
  'document-title',
  'html-has-lang',
  'html-lang-valid',
  'html-xml-lang-mismatch',
  'meta-viewport',
  'meta-viewport-large',
  'meta-refresh',
  'meta-refresh-no-exceptions',
  'page-has-heading-one',
  'bypass',
  'skip-link',
  'region',
  'landmark-one-main',
  'landmark-unique',
  'landmark-banner-is-top-level',
  'landmark-complementary-is-top-level',
  'landmark-contentinfo-is-top-level',
  'landmark-main-is-top-level',
  'landmark-no-duplicate-banner',
  'landmark-no-duplicate-contentinfo',
  'landmark-no-duplicate-main',
]);

/** Things that automated tests cannot decide. Shown in every report. */
export const MANUAL_CHECKS: { id: string; title: string; detail: string; criteria: string[] }[] = [
  {
    id: 'alt-quality',
    title: 'Alternative text is meaningful',
    detail: 'A script can see that alt text exists, not whether it describes the image or its purpose.',
    criteria: ['1.1.1'],
  },
  {
    id: 'media',
    title: 'Captions, transcripts and audio description',
    detail: 'Play each video and audio clip and check that captions are correct and a text alternative exists.',
    criteria: ['1.2.1', '1.2.2', '1.2.3', '1.2.5'],
  },
  {
    id: 'reading-order',
    title: 'Reading order and focus order make sense',
    detail: 'Turn on the screen-reader view and the tab-order overlay and follow the page from top to bottom.',
    criteria: ['1.3.2', '2.4.3'],
  },
  {
    id: 'keyboard',
    title: 'Everything works with the keyboard alone, with no trap',
    detail: 'Use the "No mouse" simulation. Open menus, dialogs and widgets, then leave them again.',
    criteria: ['2.1.1', '2.1.2'],
  },
  {
    id: 'sensory',
    title: 'Instructions do not rely on colour, shape or position alone',
    detail: 'Try the colour-blindness simulations and read the instructions as if you could not see the layout.',
    criteria: ['1.3.3', '1.4.1'],
  },
  {
    id: 'reflow',
    title: 'Content reflows at 320 px and with larger text',
    detail: 'Use "Zoom and reflow" and look for horizontal scrolling, clipped text or overlapping content.',
    criteria: ['1.4.4', '1.4.10', '1.4.12'],
  },
  {
    id: 'errors',
    title: 'Forms explain errors and help people fix them',
    detail: 'Submit a form with mistakes. The message should name the field and say what to change.',
    criteria: ['3.3.1', '3.3.3', '3.3.4'],
  },
  {
    id: 'motion',
    title: 'Moving, flashing and timed content can be controlled',
    detail: 'Check carousels, animations and session time-outs for a way to pause, stop or extend them.',
    criteria: ['2.2.1', '2.2.2', '2.3.1'],
  },
  {
    id: 'consistency',
    title: 'Navigation and help are consistent across pages',
    detail: 'Compare menus and help links on two or three pages of the site.',
    criteria: ['3.2.3', '3.2.4', '3.2.6'],
  },
];

/** Shown with every score. */
export const SCORE_NOTE =
  'Automated tests cover only part of WCAG. This score is indicative, it is not a certification or a statement of conformance. ' +
  'The items listed as needing manual review are not part of the score.';

const IMPACTS: Impact[] = ['critical', 'serious', 'moderate', 'minor'];

/** The band for a score that is already rounded to a whole number. */
export function bandFor(score: number): Band {
  if (score >= 90) return { id: 'excellent', label: 'Excellent' };
  if (score >= 75) return { id: 'good', label: 'Good' };
  if (score >= 50) return { id: 'needs-work', label: 'Needs work' };
  return { id: 'poor', label: 'Poor' };
}

/** The weight of a check: its impact decides. An unknown impact counts as moderate. */
export function weightOf(rule: Pick<RawRule, 'impact'>): number {
  return WEIGHTS[rule.impact] ?? WEIGHTS.moderate;
}

/** Which principle a check belongs to: metadata checks first, then the first success criterion. */
export function principleOf(rule: Pick<RawRule, 'id' | 'wcag'>): Principle {
  if (METADATA_RULES.has(rule.id) || rule.wcag.length === 0) return 'metadata';
  return PRINCIPLE_BY_DIGIT[rule.wcag[0].charAt(0)] ?? 'metadata';
}

/** Elements the check looked at and could decide on. A check with none does not apply to the page. */
function applicable(rule: RawRule): number {
  return rule.pass + rule.fail;
}

/** The share of applicable elements that passed, from 0 to 1. */
function passRatio(rule: RawRule): number {
  return rule.pass / applicable(rule);
}

/** Σ(weight × pass ratio) and Σ(weight) over the checks that apply. */
function totals(rules: RawRule[]): { earned: number; possible: number } {
  let earned = 0;
  let possible = 0;
  for (const rule of rules) {
    if (applicable(rule) === 0) continue;
    const w = weightOf(rule);
    earned += w * passRatio(rule);
    possible += w;
  }
  return { earned, possible };
}

/** 100 × earned / possible, rounded to a whole number. Null when no check applies. */
export function scoreOf(rules: RawRule[]): number | null {
  const { earned, possible } = totals(rules);
  return possible === 0 ? null : Math.round((100 * earned) / possible);
}

const count = (n: unknown): number => (typeof n === 'number' && Number.isFinite(n) && n > 0 ? Math.floor(n) : 0);

/** The page script is trusted to be ours, but a broken or old one must not break the report. */
function clean(raw: RawRule): RawRule | null {
  if (!raw || typeof raw.id !== 'string' || !raw.id) return null;
  return {
    ...raw,
    impact: IMPACTS.includes(raw.impact) ? raw.impact : 'moderate',
    help: raw.help || raw.id,
    description: raw.description || '',
    helpUrl: raw.helpUrl || '',
    wcag: Array.isArray(raw.wcag) ? raw.wcag : [],
    pass: count(raw.pass),
    fail: count(raw.fail),
    review: count(raw.review),
    nodes: Array.isArray(raw.nodes) ? raw.nodes : [],
    reviewNodes: Array.isArray(raw.reviewNodes) ? raw.reviewNodes : [],
  };
}

function criteriaOf(rule: RawRule): Criterion[] {
  return rule.wcag.map((id) => ({ id, name: CRITERIA[id] ?? '' }));
}

const round1 = (n: number): number => Math.round(n * 10) / 10;

/** Turns what the page sent into the report: score, sub-scores, issues, quick wins, review items. */
export function buildReport(raw: RawEvaluation): EvaluationReport {
  const rules = (raw.rules ?? []).map(clean).filter((r): r is RawRule => r !== null);
  const score = scoreOf(rules);
  const { possible } = totals(rules);

  const subScores: SubScore[] = PRINCIPLES.map(({ id, label }) => {
    const own = rules.filter((r) => principleOf(r) === id);
    const run = own.filter((r) => applicable(r) > 0);
    return {
      principle: id,
      label,
      score: scoreOf(own),
      checks: run.length,
      failed: run.filter((r) => r.fail > 0).length,
    };
  });

  // How many points of the overall score fixing this check would give: its missing share of the weight.
  const issues: (Issue & { rawGain: number })[] = rules
    .filter((r) => r.fail > 0)
    .map((r) => {
      const rawGain = possible === 0 ? 0 : (100 * weightOf(r) * (1 - passRatio(r))) / possible;
      return {
        id: r.id,
        source: r.source,
        impact: r.impact,
        help: r.help,
        description: r.description,
        helpUrl: r.helpUrl,
        criteria: criteriaOf(r),
        level: r.level,
        principle: principleOf(r),
        failing: r.fail,
        applicable: applicable(r),
        nodes: r.nodes,
        hiddenNodes: Math.max(0, r.fail - r.nodes.length),
        gain: round1(rawGain),
        rawGain,
      };
    });

  const byImpact = (a: Issue, b: Issue): number => WEIGHTS[b.impact] - WEIGHTS[a.impact];
  const strip = ({ rawGain: _unused, ...issue }: Issue & { rawGain: number }): Issue => issue;

  const ordered = [...issues].sort(
    (a, b) => byImpact(a, b) || b.rawGain - a.rawGain || a.id.localeCompare(b.id)
  );
  const quickWins = [...issues]
    .filter((i) => i.rawGain > 0)
    .sort((a, b) => b.rawGain - a.rawGain || byImpact(a, b) || a.id.localeCompare(b.id))
    .slice(0, QUICK_WIN_COUNT);

  const review: ReviewItem[] = rules
    .filter((r) => r.review > 0)
    .map((r) => ({ id: r.id, help: r.help, helpUrl: r.helpUrl, count: r.review, nodes: r.reviewNodes }))
    .sort((a, b) => b.count - a.count || a.id.localeCompare(b.id));

  const run = rules.filter((r) => applicable(r) > 0);
  const failed = run.filter((r) => r.fail > 0).length;

  return {
    url: raw.url ?? '',
    title: raw.title ?? '',
    finishedAt: raw.finishedAt ?? '',
    axeVersion: raw.axeVersion ?? '',
    score,
    band: score === null ? null : bandFor(score),
    subScores,
    issues: ordered.map(strip),
    quickWins: quickWins.map(strip),
    review,
    checksRun: run.length,
    checksFailed: failed,
    checksPassed: run.length - failed,
  };
}

// ======[ report as a file ]=========

const oneLine = (text: string): string => text.replace(/\s+/g, ' ').replace(/`/g, "'").trim();

/** The report as Markdown, for the "Download report" button. */
export function reportToMarkdown(report: EvaluationReport): string {
  const out: string[] = [];
  out.push(`# Accessibility evaluation${report.title ? `: ${oneLine(report.title)}` : ''}`, '');
  out.push(`- Page: ${report.url}`);
  if (report.finishedAt) out.push(`- Checked: ${report.finishedAt}`);
  if (report.axeVersion) out.push(`- Engine: axe-core ${report.axeVersion} plus extra checks`);
  out.push(
    report.score === null
      ? '- Score: not available (no check applied to this page)'
      : `- Score: **${report.score} / 100** (${report.band?.label})`,
    `- Checks: ${report.checksRun} applied, ${report.checksPassed} passed, ${report.checksFailed} failed`,
    '',
    `> ${SCORE_NOTE}`,
    ''
  );

  out.push('## Sub-scores', '', '| Principle | Score | Checks | Failed |', '| --- | --- | --- | --- |');
  for (const s of report.subScores) {
    out.push(`| ${s.label} | ${s.score ?? 'n/a'} | ${s.checks} | ${s.failed} |`);
  }
  out.push('');

  if (report.quickWins.length) {
    out.push('## Quick wins', '', 'Ranked by the points the score would gain.', '');
    report.quickWins.forEach((q, i) => out.push(`${i + 1}. **${oneLine(q.help)}** (+${q.gain} points, ${q.failing} elements)`));
    out.push('');
  }

  out.push(`## Issues (${report.issues.length})`, '');
  if (!report.issues.length) out.push('No failing checks.', '');
  for (const issue of report.issues) {
    const criteria = issue.criteria.map((c) => `${c.id}${c.name ? ' ' + c.name : ''}`).join('; ');
    out.push(`### ${oneLine(issue.help)}`, '');
    out.push(`- Impact: ${issue.impact}${issue.level ? `, level ${issue.level}` : ''}`);
    if (criteria) out.push(`- WCAG: ${criteria}`);
    out.push(`- Failing: ${issue.failing} of ${issue.applicable} elements (+${issue.gain} points if fixed)`);
    if (issue.helpUrl) out.push(`- More: ${issue.helpUrl}`);
    out.push('');
    for (const node of issue.nodes) {
      out.push(`- \`${oneLine(node.target)}\``, `  - Element: \`${oneLine(node.html)}\``);
      if (node.message) out.push(`  - Fix: ${oneLine(node.message)}`);
    }
    if (issue.hiddenNodes > 0) out.push(`- …and ${issue.hiddenNodes} more`);
    out.push('');
  }

  out.push('## Needs manual review', '');
  for (const item of report.review) {
    out.push(`- **${oneLine(item.help)}**: ${item.count} elements could not be decided automatically`);
  }
  for (const m of MANUAL_CHECKS) {
    out.push(`- **${m.title}** (${m.criteria.join(', ')}): ${m.detail}`);
  }
  out.push('');
  return out.join('\n');
}
