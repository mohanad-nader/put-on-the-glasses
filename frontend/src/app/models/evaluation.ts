export type Impact = 'critical' | 'serious' | 'moderate' | 'minor';
export type Principle = 'perceivable' | 'operable' | 'understandable' | 'robust' | 'metadata';
export type BandId = 'excellent' | 'good' | 'needs-work' | 'poor';

/** One element reported by a check: where it is, what it looks like and what to change. */
export interface RawNode {
  target: string;
  html: string;
  message: string;
  impact: Impact | null;
}

/**
 * What the injected script sends for one check (an axe rule or one of our own).
 * pass and fail count elements, review counts elements axe could not decide on.
 */
export interface RawRule {
  id: string;
  source: 'axe' | 'potg';
  impact: Impact;
  help: string;
  description: string;
  helpUrl: string;
  wcag: string[];
  level: 'A' | 'AA' | 'AAA' | null;
  bestPractice: boolean;
  pass: number;
  fail: number;
  review: number;
  nodes: RawNode[];
  reviewNodes: RawNode[];
}

/** The message "eval-result" from the page. */
export interface RawEvaluation {
  url: string;
  title: string;
  axeVersion: string;
  finishedAt: string;
  rules: RawRule[];
}

export interface Criterion {
  id: string;
  name: string;
}

/** A failing check, with how many points of the score it costs. */
export interface Issue {
  id: string;
  source: 'axe' | 'potg';
  impact: Impact;
  help: string;
  description: string;
  helpUrl: string;
  criteria: Criterion[];
  level: 'A' | 'AA' | 'AAA' | null;
  principle: Principle;
  failing: number;
  applicable: number;
  nodes: RawNode[];
  hiddenNodes: number;
  gain: number;
}

export interface SubScore {
  principle: Principle;
  label: string;
  score: number | null;
  checks: number;
  failed: number;
}

export interface Band {
  id: BandId;
  label: string;
}

/** A check that needs a person to look at it. */
export interface ReviewItem {
  id: string;
  help: string;
  helpUrl: string;
  count: number;
  nodes: RawNode[];
}

export interface EvaluationReport {
  url: string;
  title: string;
  finishedAt: string;
  axeVersion: string;
  score: number | null;
  band: Band | null;
  subScores: SubScore[];
  issues: Issue[];
  quickWins: Issue[];
  review: ReviewItem[];
  checksRun: number;
  checksFailed: number;
  checksPassed: number;
}
