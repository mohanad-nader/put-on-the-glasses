# Milestone 3: what changed and how to check it

Each row answers one cause from the Milestone 2 report.

## Priority 1: blank pages

| Cause | Fix | Where |
| --- | --- | --- |
| Single-page apps cannot route | The page's address bar is moved to the real path, `history` is wrapped, `<base>` follows it. A catch-all route sends reloads back into the proxy | `sim/05-net.js`, `FallbackController` |
| Script and API requests blocked (CORS) | `fetch` and XHR to the page's own site go through `/api/r/{scheme}/{host}/{path}`. Module scripts and modulepreload of the same site do too, and an import map covers absolute imports | `ProxyController.raw`, `RawPath`, `HtmlRewriter.routeModuleScripts` |
| Meta refresh deleted | The refresh is kept and its address goes through the proxy | `HtmlRewriter.followRefresh` |
| Unlabelled or non-HTML answers | Body sniffing for HTML, and non-HTML answers to POSTs and API calls are returned, not redirected | `ProxyService.looksLikeHtml` |
| Bot protection | Browser User-Agent, cookie jar per tester session, upstream status shown | `ProxyService`, `SessionStore` |
| No feedback | Banners for slow loads, pages that never report, and 401/403/429/5xx answers | `FrameBridgeService`, `site-frame` |

## Priority 2: videos

`allow="autoplay; fullscreen; encrypted-media; picture-in-picture"`, `allowfullscreen`, sandbox adds `allow-modals` and `allow-presentation`.
The referrer policy is `strict-origin-when-cross-origin` on the iframe and on every proxied page, so players see the embedding origin.
Streaming players that use `fetch` or XHR go through `/api/r`. Check with `docs/proxy-video.html`.

## Priority 3: login pages

Multipart and JSON bodies are forwarded unchanged, `Origin` and `Referer` are sent, 307 and 308 keep the method and body, 303 becomes GET.
Forms built by scripts, `formaction` buttons, `form.submit()` and `window.open` are rewritten at run time. A non-HTML answer after a POST is shown, not redirected.
Any other exception shows the friendly banner (`ProxyErrorHandler`).

## Security notes

- Cookies live in memory only, one jar per tester browser, forgotten after 30 idle minutes, at most 1000 sessions.
- Form bodies, cookies and addresses are never logged. Only the exception class is.
- Passwords pass through our server when someone logs in through the proxy. Use test accounts.
- Every redirect hop and every `/api/r` address goes through `UrlGuard`.
- Single sign-on pop-ups, CAPTCHAs and frame-busting scripts (`window.top` cannot be replaced) are out of scope.

## Not done

`srcset` and CSS `url()` are not rewritten: images and stylesheets load straight from the site through the base tag and do not need CORS.
`needsProxy` in the state service is still unused outside its tests.

## Tests

- Backend: `ProxyServiceTest`, `HtmlRewriterTest`, `RawPathTest`, `SessionStoreTest`, `FormQueryTest`
- In-page hooks (jsdom): `backend/src/test/js/net-hooks.test.cjs`. Run with `npm i jsdom` somewhere and `NODE_PATH=<that>/node_modules node net-hooks.test.cjs`
- Frontend: `ng test`
