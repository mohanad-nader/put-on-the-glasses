// ======[ 50-evaluate.js ]=========
// Evaluation mode, page side. When the tester app sends an "evaluate" message, this module
// loads axe-core on demand, runs it together with a few extra checks that axe does not have,
// and sends the raw findings back as "eval-result". The score is calculated in the tester app.
// On failure it sends { error: '...' } instead, so the tester never waits for nothing.
(function () {
  const P = window.__potg;
  if (!P || P.evaluate) return;

  const AXE_URL = location.origin + '/api/eval/axe.js';
  const NODE_LIMIT = 15;
  const SNIPPET_LIMIT = 240;
  const MESSAGE_LIMIT = 400;
  const OVERLAYS = '#potg-taborder, #potg-cursor';
  const MIN_TARGET = 24;
  const FOCUS_SAMPLE = 60;           // how many keyboard stops the focus-indicator check tries
  const FALLBACK_IMPACT = 'moderate';

  // axe only reports an impact for failures, so the impact of every default rule is kept here
  // and used for rules that passed. A rule that is not in the table (a newer axe-core) gets
  // FALLBACK_IMPACT. Failures always use the impact axe reports for the element.
  const IMPACT = {
    'accesskeys': 'serious', 'area-alt': 'critical', 'aria-allowed-attr': 'critical',
    'aria-allowed-role': 'minor', 'aria-braille-equivalent': 'serious', 'aria-command-name': 'serious',
    'aria-conditional-attr': 'serious', 'aria-deprecated-role': 'minor', 'aria-dialog-name': 'serious',
    'aria-hidden-body': 'critical', 'aria-hidden-focus': 'serious', 'aria-input-field-name': 'serious',
    'aria-meter-name': 'serious', 'aria-progressbar-name': 'serious', 'aria-prohibited-attr': 'serious',
    'aria-required-attr': 'critical', 'aria-required-children': 'critical', 'aria-required-parent': 'critical',
    'aria-roledescription': 'serious', 'aria-roles': 'critical', 'aria-text': 'serious',
    'aria-toggle-field-name': 'serious', 'aria-tooltip-name': 'serious', 'aria-treeitem-name': 'serious',
    'aria-valid-attr': 'critical', 'aria-valid-attr-value': 'critical', 'audio-caption': 'critical',
    'autocomplete-valid': 'serious', 'avoid-inline-spacing': 'serious', 'blink': 'serious',
    'button-name': 'critical', 'bypass': 'serious', 'color-contrast': 'serious',
    'color-contrast-enhanced': 'serious', 'css-orientation-lock': 'serious', 'definition-list': 'serious',
    'dlitem': 'serious', 'document-title': 'serious', 'duplicate-id': 'minor',
    'duplicate-id-active': 'serious', 'duplicate-id-aria': 'critical', 'empty-heading': 'minor',
    'empty-table-header': 'minor', 'focus-order-semantics': 'minor', 'form-field-multiple-labels': 'moderate',
    'frame-focusable-content': 'serious', 'frame-tested': 'critical', 'frame-title': 'serious',
    'frame-title-unique': 'serious', 'heading-order': 'moderate', 'hidden-content': 'minor',
    'html-has-lang': 'serious', 'html-lang-valid': 'serious', 'html-xml-lang-mismatch': 'moderate',
    'identical-links-same-purpose': 'minor', 'image-alt': 'critical', 'image-redundant-alt': 'minor',
    'input-button-name': 'critical', 'input-image-alt': 'critical', 'label': 'critical',
    'label-content-name-mismatch': 'serious', 'label-title-only': 'serious',
    'landmark-banner-is-top-level': 'moderate', 'landmark-complementary-is-top-level': 'moderate',
    'landmark-contentinfo-is-top-level': 'moderate', 'landmark-main-is-top-level': 'moderate',
    'landmark-no-duplicate-banner': 'moderate', 'landmark-no-duplicate-contentinfo': 'moderate',
    'landmark-no-duplicate-main': 'moderate', 'landmark-one-main': 'moderate', 'landmark-unique': 'moderate',
    'link-in-text-block': 'serious', 'link-name': 'serious', 'list': 'serious', 'listitem': 'serious',
    'marquee': 'serious', 'meta-refresh': 'critical', 'meta-refresh-no-exceptions': 'minor',
    'meta-viewport': 'critical', 'meta-viewport-large': 'minor', 'nested-interactive': 'serious',
    'no-autoplay-audio': 'moderate', 'object-alt': 'serious', 'p-as-heading': 'serious',
    'page-has-heading-one': 'moderate', 'presentation-role-conflict': 'minor', 'region': 'moderate',
    'role-img-alt': 'serious', 'scope-attr-valid': 'moderate', 'scrollable-region-focusable': 'serious',
    'select-name': 'critical', 'server-side-image-map': 'minor', 'skip-link': 'moderate',
    'summary-name': 'serious', 'svg-img-alt': 'serious', 'tabindex': 'serious',
    'table-duplicate-name': 'minor', 'table-fake-caption': 'serious', 'target-size': 'serious',
    'td-has-header': 'critical', 'td-headers-attr': 'serious', 'th-has-data-cells': 'serious',
    'valid-lang': 'serious', 'video-caption': 'critical',
  };
  const RANK = { minor: 1, moderate: 2, serious: 3, critical: 4 };

  // The first line of a long text, whitespace squeezed, for reports.
  function clip(text, max) {
    const t = String(text || '').replace(/\s+/g, ' ').trim();
    return t.length > max ? t.slice(0, max - 1) + '…' : t;
  }

  // The tag with its attributes, cut to a readable length, without the markers our own scripts add.
  function snippet(el) {
    return clip(el.outerHTML.replace(/ data-potg-id="[^"]*"/g, ''), SNIPPET_LIMIT);
  }

  // A short CSS path to the element: its id when unique, otherwise tag names with positions.
  function selectorOf(el) {
    const parts = [];
    for (let n = el; n && n.nodeType === 1 && parts.length < 5; n = n.parentElement) {
      if (n.id && document.querySelectorAll('#' + CSS.escape(n.id)).length === 1) {
        parts.unshift('#' + CSS.escape(n.id));
        break;
      }
      let part = n.localName;
      const parent = n.parentElement;
      if (parent) {
        const same = Array.from(parent.children).filter((c) => c.localName === n.localName);
        if (same.length > 1) part += ':nth-of-type(' + (same.indexOf(n) + 1) + ')';
      }
      parts.unshift(part);
      if (n === document.body) break;
    }
    return parts.join(' > ');
  }

  // True when the element takes up space on the page and is not hidden.
  function isVisible(el) {
    return el.getClientRects().length > 0 && getComputedStyle(el).visibility !== 'hidden';
  }

  // Our own overlays (tab-order badges, cursor) are never part of the site.
  function isOurs(el) {
    return !!(el.closest && el.closest(OVERLAYS));
  }

  // The area a person has to hit. A checkbox or radio button counts together with its label.
  function targetBox(el) {
    let box = el.getBoundingClientRect();
    if (el.labels && el.labels.length) {
      Array.from(el.labels).forEach((label) => {
        const r = label.getBoundingClientRect();
        if (r.width * r.height > box.width * box.height) box = r;
      });
    }
    return box;
  }

  // WCAG exempts a link that sits inside a sentence.
  function isLinkInText(el) {
    if (el.localName !== 'a' || getComputedStyle(el).display !== 'inline' || !el.parentElement) return false;
    const around = (el.parentElement.textContent || '').replace(el.textContent || '', '');
    return around.replace(/\s+/g, '').length > 0;
  }

  // ======[ our own checks ]=========
  // Each returns a rule in the same shape as the ones made from axe results, or null when the
  // page has nothing the check applies to.
  function ownRule(id, fields) {
    return Object.assign(
      { id, source: 'potg', bestPractice: false, pass: 0, fail: 0, review: 0, nodes: [], reviewNodes: [] },
      fields
    );
  }

  function ownNode(el, message, impact) {
    return { target: selectorOf(el), html: snippet(el), message, impact };
  }

  // Applies WCAG 2.5.8: a target passes when it is at least 24 by 24 px, or when a 24 px circle
  // centred on it touches no other target.
  function checkTargetSize() {
    const selector =
      'a[href], button, input:not([type="hidden"]), select, textarea, summary, [role="button"], [role="link"], ' +
      '[role="checkbox"], [role="radio"], [role="switch"], [role="tab"], [role="menuitem"], ' +
      '[role="menuitemcheckbox"], [role="menuitemradio"], [role="option"], [role="slider"], ' +
      '[role="spinbutton"], [role="textbox"], [role="combobox"], [tabindex]:not([tabindex="-1"])';
    const seen = new Set();
    const targets = [];
    document.querySelectorAll(selector).forEach((el) => {
      if (seen.has(el) || el.disabled || isOurs(el) || !isVisible(el) || el.closest('[inert]')) return;
      if (isLinkInText(el)) return;
      const box = targetBox(el);
      if (box.width === 0 || box.height === 0) return;
      seen.add(el);
      targets.push({ el, box });
    });
    if (!targets.length) return null;

    const small = targets.filter((t) => t.box.width < MIN_TARGET || t.box.height < MIN_TARGET);
    const R = MIN_TARGET / 2;
    const center = (b) => ({ x: b.left + b.width / 2, y: b.top + b.height / 2 });
    // distance from a point to the nearest point of a rectangle
    const gap = (p, b) => {
      const dx = Math.max(b.left - p.x, 0, p.x - b.right);
      const dy = Math.max(b.top - p.y, 0, p.y - b.bottom);
      return Math.hypot(dx, dy);
    };

    const failing = [];
    small.forEach((t) => {
      const c = center(t.box);
      const crowded = targets.some((o) => {
        if (o === t || o.el.contains(t.el) || t.el.contains(o.el)) return false;
        const touchesBox = gap(c, o.box) < R;
        const oc = center(o.box);
        const touchesCircle =
          (o.box.width < MIN_TARGET || o.box.height < MIN_TARGET) && Math.hypot(oc.x - c.x, oc.y - c.y) < MIN_TARGET;
        return touchesBox || touchesCircle;
      });
      if (crowded) failing.push(t);
    });

    const nodes = failing.slice(0, NODE_LIMIT).map((t) =>
      ownNode(
        t.el,
        'Make the target at least ' + MIN_TARGET + ' by ' + MIN_TARGET + ' CSS px (it is ' +
          Math.round(t.box.width) + ' by ' + Math.round(t.box.height) + ' px), or leave ' + MIN_TARGET +
          ' px of free space around it.',
        'serious'
      )
    );
    return ownRule('potg-target-size', {
      impact: 'serious',
      help: 'Interactive targets must be at least 24 by 24 px or have enough space around them',
      description: 'Small targets that sit close to other targets are hard to hit with a finger, a mouse or a shaky hand.',
      helpUrl: 'https://www.w3.org/WAI/WCAG22/Understanding/target-size-minimum.html',
      wcag: ['2.5.8'],
      level: 'AA',
      pass: targets.length - failing.length,
      fail: failing.length,
      nodes,
    });
  }

  // The properties that a focus indicator usually changes.
  const FOCUS_PROPS = [
    'outlineStyle', 'outlineWidth', 'outlineColor', 'outlineOffset', 'boxShadow', 'borderTopColor',
    'borderBottomColor', 'borderLeftColor', 'borderRightColor', 'borderTopWidth', 'borderBottomWidth',
    'backgroundColor', 'backgroundImage', 'color', 'textDecorationLine', 'textDecorationColor', 'opacity',
  ];
  const look = (el) => {
    const cs = getComputedStyle(el);
    return FOCUS_PROPS.map((p) => cs[p]).join('|');
  };

  // WCAG 2.4.7 cannot be decided by a script (the indicator may sit on a parent or a pseudo-element),
  // so keyboard stops that show no change at all are sent for review, never counted as failures.
  function checkFocusIndicator() {
    if (!document.hasFocus()) window.focus();
    if (!document.hasFocus()) return null;   // an unfocused frame never matches :focus, so the result would mean nothing
    const stops = Array.from(
      document.querySelectorAll(
        'a[href], button, input:not([type="hidden"]), select, textarea, summary, [tabindex]:not([tabindex="-1"])'
      )
    )
      .filter((el) => !el.disabled && !isOurs(el) && isVisible(el) && !el.closest('[inert]'))
      .slice(0, FOCUS_SAMPLE);
    if (!stops.length) return null;

    const before = document.activeElement;
    const sx = window.scrollX, sy = window.scrollY;
    let pass = 0;
    const review = [];
    stops.forEach((el) => {
      try {
        const rest = look(el);
        el.focus({ preventScroll: true });
        if (document.activeElement !== el) return;   // refused focus, nothing to judge
        if (look(el) !== rest) pass++;
        else review.push(el);
        el.blur();
      } catch (e) { /* a page script that throws on focus must not stop the evaluation */ }
    });
    try {
      if (before && before !== document.body && before.focus) before.focus({ preventScroll: true });
    } catch (e) { /* ignore */ }
    window.scrollTo(sx, sy);

    return ownRule('potg-focus-indicator', {
      impact: 'serious',
      help: 'Keyboard focus should be visible',
      description:
        'Checked on up to ' + FOCUS_SAMPLE + ' keyboard stops. A stop that looks the same with and without focus may have no ' +
        'visible indicator. Tab through the page to confirm.',
      helpUrl: 'https://www.w3.org/WAI/WCAG22/Understanding/focus-visible.html',
      wcag: ['2.4.7'],
      level: 'AA',
      pass,
      review: review.length,
      reviewNodes: review.slice(0, NODE_LIMIT).map((el) =>
        ownNode(el, 'No visible change was found when this element receives focus. Check it with the Tab key.', null)
      ),
    });
  }

  // ======[ axe results to our shape ]=========
  function criteriaOf(tags) {
    const out = [];
    tags.forEach((t) => {
      const m = /^wcag(\d)(\d)(\d{1,2})$/.exec(t);
      if (m) out.push(m[1] + '.' + m[2] + '.' + m[3]);
    });
    return out;
  }

  // The lowest level a rule is tagged with: a rule tagged wcag2a is an A rule even if it also carries wcag21aa.
  function levelOf(tags) {
    if (tags.some((t) => /^wcag2(1|2)?a$/.test(t))) return 'A';
    if (tags.some((t) => /^wcag2(1|2)?aa$/.test(t))) return 'AA';
    if (tags.some((t) => /^wcag2(1|2)?aaa$/.test(t))) return 'AAA';
    return null;
  }

  function nodeTarget(node) {
    const t = node.target || [];
    return t.map((part) => (Array.isArray(part) ? part.join(' ') : String(part))).join(' >> ');
  }

  function nodeMessage(node) {
    if (node.failureSummary) return clip(node.failureSummary, MESSAGE_LIMIT);
    const checks = [].concat(node.any || [], node.all || [], node.none || []);
    return clip(checks.map((c) => c.message).filter(Boolean).join(' '), MESSAGE_LIMIT);
  }

  function rawNode(node, fallbackImpact) {
    return {
      target: nodeTarget(node),
      html: clip(String(node.html || '').replace(/ data-potg-id="[^"]*"/g, ''), SNIPPET_LIMIT),
      message: nodeMessage(node),
      impact: node.impact || fallbackImpact || null,
    };
  }

  function worst(nodes, fallback) {
    let best = null;
    nodes.forEach((n) => {
      if (n.impact && (!best || RANK[n.impact] > RANK[best])) best = n.impact;
    });
    return best || fallback;
  }

  function fromAxe(results) {
    const rules = new Map();
    const entry = (r) => {
      if (!rules.has(r.id)) {
        const tags = r.tags || [];
        rules.set(r.id, {
          id: r.id, source: 'axe', impact: IMPACT[r.id] || FALLBACK_IMPACT, help: r.help || r.id,
          description: r.description || '', helpUrl: r.helpUrl || '', wcag: criteriaOf(tags), level: levelOf(tags),
          bestPractice: tags.indexOf('best-practice') >= 0, pass: 0, fail: 0, review: 0, nodes: [], reviewNodes: [],
        });
      }
      return rules.get(r.id);
    };
    (results.passes || []).forEach((r) => { entry(r).pass = r.nodes.length; });
    (results.violations || []).forEach((r) => {
      const rule = entry(r);
      rule.fail = r.nodes.length;
      rule.nodes = r.nodes.slice(0, NODE_LIMIT).map((n) => rawNode(n, r.impact));
      rule.impact = worst(r.nodes, r.impact || rule.impact);
    });
    (results.incomplete || []).forEach((r) => {
      const rule = entry(r);
      rule.review = r.nodes.length;
      rule.reviewNodes = r.nodes.slice(0, NODE_LIMIT).map((n) => rawNode(n, null));
    });
    return Array.from(rules.values());
  }

  // ======[ loading axe ]=========
  let axePromise = null;
  function loadAxe() {
    if (window.axe && typeof window.axe.run === 'function') return Promise.resolve(window.axe);
    if (window.__POTG_REMOTE) {
      // in remote mode the tester server puts axe into the page, the page's own site cannot serve it
      return Promise.reject(new Error('axe-core is not installed on the tester server. Run backend/scripts/vendor-axe.cjs.'));
    }
    if (axePromise) return axePromise;
    axePromise = new Promise((resolve, reject) => {
      const s = document.createElement('script');
      s.src = AXE_URL;
      s.onload = () => (window.axe ? resolve(window.axe) : reject(new Error('axe-core loaded but did not start.')));
      s.onerror = () => reject(new Error('axe-core could not be loaded from the tester server. Run backend/scripts/vendor-axe.cjs once.'));
      (document.head || document.documentElement).appendChild(s);
    }).catch((err) => {
      axePromise = null;   // let the next attempt try again
      throw err;
    });
    return axePromise;
  }

  // ======[ run ]=========
  let running = false;

  async function run() {
    if (running) return;
    running = true;
    try {
      const axe = await loadAxe();
      const results = await axe.run({ exclude: OVERLAYS.split(',').map((s) => [s.trim()]) }, {
        resultTypes: ['violations', 'passes', 'incomplete'],
      });
      const rules = fromAxe(results);

      // our own checks never replace an axe rule that already covers the same thing
      const covered = new Set(rules.filter((r) => r.pass + r.fail + r.review > 0).map((r) => r.id));
      const extra = [];
      [['target-size', checkTargetSize], ['potg-focus-indicator', checkFocusIndicator]].forEach(([axeId, check]) => {
        if (covered.has(axeId)) return;
        try {
          const rule = check();
          if (rule) extra.push(rule);
        } catch (e) { /* one broken check must not lose the other results */ }
      });

      P.send('eval-result', {
        url: P.pageUrl,
        title: document.title || '',
        axeVersion: axe.version || '',
        finishedAt: new Date().toISOString(),
        rules: rules.concat(extra),
      });
    } catch (err) {
      P.send('eval-result', { error: String((err && err.message) || err || 'The evaluation failed.') });
    } finally {
      running = false;
    }
  }

  P.evaluate = run;
  // ======[ module contract (section 5.6) ]=========
  P.modules.evaluate = {
    onMessage(m) {
      if (m && m.type === 'evaluate') run();
    },
  };
})();
