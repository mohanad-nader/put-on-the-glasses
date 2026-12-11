# put-on-the-glasses
Accessibility tester &amp; evaluator


## Frontend

```
cd frontend
npm ci
npm start        # http://localhost:4200
npm test         # unit tests (Vitest)
```


## backend
```
cd backend
.\mvnw.cmd spring-boot:run
```


Milestone 1 (wrapper mode): color blindness, low vision, zoom and reflow, no mouse.

## Evaluation mode

The tester page has an **Evaluate page** button. It opens the site through the proxy, runs
[axe-core](https://github.com/dequelabs/axe-core) plus a few extra checks (target size, focus indicator) inside the page
(`backend/src/main/resources/sim/50-evaluate.js`) and sends the raw findings back to Angular, which calculates the report
(`frontend/src/app/services/evaluation-report.ts`).

- **Score** = 100 × Σ(weight × pass ratio) / Σ(weight) over the checks that apply to the page. Weights by impact: critical 10,
  serious 7, moderate 3, minor 1. The pass ratio is passing elements / (passing + failing elements) for one check.
- **Sub-scores** for Perceivable, Operable, Understandable, Robust and Metadata, and **bands**: 90+ excellent, 75 to 89 good,
  50 to 74 needs work, below 50 poor.
- Every issue lists the elements, the WCAG criteria and the fix text from axe. **Quick wins** rank fixes by the points the score would gain.
- Items axe could not decide, and a fixed list of things only a person can check, are listed as **needs manual review**.
  Automated tests cover only part of WCAG, so the score is indicative, not a certification.
- The report can be downloaded as Markdown or JSON.

One-time setup, because axe-core is served by the backend from `src/main/resources/eval/axe.min.js`:

```
cd backend
npm install --no-save --prefix .axe axe-core
node scripts/vendor-axe.cjs .axe/node_modules/axe-core
```

Add `.axe/` to your ignore list if you do not want it tracked. axe-core is MPL-2.0 licensed.
