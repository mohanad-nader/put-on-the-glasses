import { describe, expect, it } from 'vitest';
import { RawEvaluation, RawRule } from '../models/evaluation';
import {
  MANUAL_CHECKS,
  QUICK_WIN_COUNT,
  WEIGHTS,
  bandFor,
  buildReport,
  principleOf,
  reportToMarkdown,
  scoreOf,
} from './evaluation-report';

function rule(over: Partial<RawRule> & { id: string }): RawRule {
  return {
    source: 'axe',
    impact: 'serious',
    help: over.id,
    description: '',
    helpUrl: 'https://example.com/' + over.id,
    wcag: ['1.1.1'],
    level: 'A',
    bestPractice: false,
    pass: 0,
    fail: 0,
    review: 0,
    nodes: [],
    reviewNodes: [],
    ...over,
  };
}

function raw(rules: RawRule[]): RawEvaluation {
  return { url: 'https://example.com/', title: 'Example', axeVersion: '4.14.1', finishedAt: '2026-01-01T00:00:00Z', rules };
}

describe('bandFor', () => {
  it('uses the agreed limits', () => {
    expect(bandFor(100).id).toBe('excellent');
    expect(bandFor(90).id).toBe('excellent');
    expect(bandFor(89).id).toBe('good');
    expect(bandFor(75).id).toBe('good');
    expect(bandFor(74).id).toBe('needs-work');
    expect(bandFor(50).id).toBe('needs-work');
    expect(bandFor(49).id).toBe('poor');
    expect(bandFor(0).id).toBe('poor');
  });
});

describe('scoreOf', () => {
  it('is 100 when everything passes', () => {
    expect(scoreOf([rule({ id: 'a', pass: 5 }), rule({ id: 'b', pass: 1, impact: 'minor' })])).toBe(100);
  });

  it('weights each check by impact and multiplies by its pass ratio', () => {
    // critical 10 × 0.5 + minor 1 × 1 = 6 of 11 → 54.5 → 55
    const rules = [
      rule({ id: 'a', impact: 'critical', pass: 1, fail: 1 }),
      rule({ id: 'b', impact: 'minor', pass: 4 }),
    ];
    expect(scoreOf(rules)).toBe(Math.round((100 * 6) / (WEIGHTS.critical + WEIGHTS.minor)));
    expect(scoreOf(rules)).toBe(55);
  });

  it('ignores checks that do not apply and checks that only need review', () => {
    const rules = [
      rule({ id: 'a', pass: 2 }),
      rule({ id: 'none' }),
      rule({ id: 'review', review: 3, impact: 'critical' }),
    ];
    expect(scoreOf(rules)).toBe(100);
  });

  it('is null when nothing applies', () => {
    expect(scoreOf([])).toBeNull();
    expect(scoreOf([rule({ id: 'a', review: 1 })])).toBeNull();
  });
});

describe('principleOf', () => {
  it('follows the first success criterion', () => {
    expect(principleOf({ id: 'x', wcag: ['1.4.3'] })).toBe('perceivable');
    expect(principleOf({ id: 'x', wcag: ['2.5.8'] })).toBe('operable');
    expect(principleOf({ id: 'x', wcag: ['3.3.2'] })).toBe('understandable');
    expect(principleOf({ id: 'x', wcag: ['4.1.2'] })).toBe('robust');
  });

  it('puts page-level and unmapped checks under metadata', () => {
    expect(principleOf({ id: 'document-title', wcag: ['2.4.2'] })).toBe('metadata');
    expect(principleOf({ id: 'region', wcag: [] })).toBe('metadata');
  });
});

describe('buildReport', () => {
  const report = buildReport(
    raw([
      rule({
        id: 'image-alt',
        impact: 'critical',
        pass: 8,
        fail: 2,
        nodes: [{ target: 'img', html: '<img>', message: 'Add alt text', impact: 'critical' }],
        wcag: ['1.1.1'],
      }),
      rule({ id: 'color-contrast', impact: 'serious', pass: 10, fail: 10, wcag: ['1.4.3'], level: 'AA' }),
      rule({ id: 'target', source: 'potg', impact: 'serious', wcag: ['2.5.8'], pass: 5 }),
      rule({ id: 'document-title', impact: 'serious', wcag: ['2.4.2'], pass: 1 }),
      rule({ id: 'aria-x', review: 4, reviewNodes: [{ target: 'div', html: '<div>', message: '', impact: null }], wcag: ['4.1.2'] }),
    ])
  );

  it('calculates the score and the band', () => {
    // (10×0.8 + 7×0.5 + 7×1 + 7×1) / 31 = 25.5 / 31 = 82.3
    expect(report.score).toBe(82);
    expect(report.band?.id).toBe('good');
  });

  it('splits the score by principle', () => {
    const by = Object.fromEntries(report.subScores.map((s) => [s.principle, s]));
    expect(by['perceivable'].score).toBe(Math.round((100 * (8 + 3.5)) / 17));
    expect(by['perceivable'].failed).toBe(2);
    expect(by['operable'].score).toBe(100);
    expect(by['metadata'].score).toBe(100);
    expect(by['understandable'].score).toBeNull();
    expect(by['robust'].checks).toBe(0);
  });

  it('counts checks', () => {
    expect(report.checksRun).toBe(4);
    expect(report.checksFailed).toBe(2);
    expect(report.checksPassed).toBe(2);
  });

  it('lists issues by impact and says how many elements are not shown', () => {
    expect(report.issues.map((i) => i.id)).toEqual(['image-alt', 'color-contrast']);
    expect(report.issues[0].hiddenNodes).toBe(1);
    expect(report.issues[0].applicable).toBe(10);
    expect(report.issues[0].criteria).toEqual([{ id: '1.1.1', name: 'Non-text Content' }]);
  });

  it('ranks quick wins by the points they would gain', () => {
    // image-alt: 100×10×0.2/31 = 6.5, color-contrast: 100×7×0.5/31 = 11.3
    expect(report.quickWins.map((i) => i.id)).toEqual(['color-contrast', 'image-alt']);
    expect(report.quickWins[0].gain).toBe(11.3);
    expect(report.quickWins[1].gain).toBe(6.5);
  });

  it('fixing the top quick win gives exactly the gain that was promised', () => {
    const before = scoreOf([
      rule({ id: 'a', impact: 'serious', pass: 1, fail: 1 }),
      rule({ id: 'b', impact: 'serious', pass: 1 }),
    ])!;
    const after = scoreOf([
      rule({ id: 'a', impact: 'serious', pass: 2 }),
      rule({ id: 'b', impact: 'serious', pass: 1 }),
    ])!;
    expect(after - before).toBe(25);
  });

  it('keeps at most QUICK_WIN_COUNT quick wins', () => {
    const many = buildReport(
      raw(Array.from({ length: 9 }, (_, i) => rule({ id: 'r' + i, pass: 1, fail: 1 })))
    );
    expect(many.issues).toHaveLength(9);
    expect(many.quickWins).toHaveLength(QUICK_WIN_COUNT);
  });

  it('lists checks that need a person', () => {
    expect(report.review).toEqual([
      { id: 'aria-x', help: 'aria-x', helpUrl: 'https://example.com/aria-x', count: 4, nodes: [expect.anything()] },
    ]);
  });

  it('survives an empty or broken result', () => {
    const empty = buildReport(raw([]));
    expect(empty.score).toBeNull();
    expect(empty.band).toBeNull();
    expect(empty.subScores).toHaveLength(5);
    const broken = buildReport({ rules: [null, { id: 'x', pass: 'many', fail: -3 }] } as unknown as RawEvaluation);
    expect(broken.score).toBeNull();
    expect(broken.checksRun).toBe(0);
  });
});

describe('reportToMarkdown', () => {
  it('has the score, the fix for each element, the manual checks and the disclaimer', () => {
    const md = reportToMarkdown(
      buildReport(
        raw([
          rule({
            id: 'image-alt',
            pass: 1,
            fail: 1,
            help: 'Images need `alt`',
            nodes: [{ target: 'main > img', html: '<img src="a.png">', message: 'Add alt text', impact: 'critical' }],
          }),
        ])
      )
    );
    expect(md).toContain('**50 / 100** (Needs work)');
    expect(md).toContain('`main > img`');
    expect(md).toContain('Fix: Add alt text');
    expect(md).toContain('Images need \'alt\'');
    expect(md).toContain('not a certification');
    expect(md).toContain(MANUAL_CHECKS[0].title);
  });
});
