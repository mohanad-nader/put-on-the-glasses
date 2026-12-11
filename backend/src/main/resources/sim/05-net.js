// Keeps the page inside the proxy while it runs: fetch, XHR, history, scripted forms, cookies.
(function () {
  const P = window.__potg;
  if (!P || P.net) return;

  const proxyOrigin = location.origin;
  const proxyBase = proxyOrigin + '/api/proxy';
  const rawBase = proxyOrigin + '/api/r';
  const enc = encodeURIComponent;
  const isWeb = (u) => u.protocol === 'http:' || u.protocol === 'https:';

  // last two labels, or three for names like bbc.co.uk
  function site(host) {
    const p = host.toLowerCase().split('.');
    if (p.length <= 2) return host.toLowerCase();
    const short = ['co', 'com', 'org', 'net', 'gov', 'edu', 'ac'];
    const keep = p[p.length - 1].length === 2 && short.indexOf(p[p.length - 2]) >= 0 ? 3 : 2;
    return p.slice(-keep).join('.');
  }

  // the real address of something the page asked for, or null if it is not a web address
  function real(url) {
    try {
      const u = new URL(String(url), P.pageUrl);
      return isWeb(u) ? u : null;
    } catch (e) {
      return null;
    }
  }

  // API calls to the page's own site go through /api/r, other sites are left alone
  function viaRaw(url) {
    const u = real(url);
    if (!u) return url;
    if (u.origin === proxyOrigin) return url; // already ours
    if (site(u.hostname) !== site(new URL(P.pageUrl).hostname)) return url;
    return rawBase + '/' + u.protocol.slice(0, -1) + '/' + u.host + u.pathname + u.search;
  }

  function viaPage(url) {
    const u = real(url);
    return u ? proxyBase + '?_u=' + enc(u.href) : url;
  }

  // ---- fetch and XHR ----
  const origFetch = window.fetch;
  if (origFetch) {
    window.fetch = function (input, init) {
      if (typeof input === 'string' || input instanceof URL) return origFetch.call(this, viaRaw(input), init);
      if (input && input.url) {
        const to = viaRaw(input.url);
        if (to !== input.url) return origFetch.call(this, new Request(to, input), init);
      }
      return origFetch.call(this, input, init);
    };
  }
  const origOpen = window.XMLHttpRequest && XMLHttpRequest.prototype.open;
  if (origOpen) {
    XMLHttpRequest.prototype.open = function (method, url) {
      const args = Array.prototype.slice.call(arguments);
      args[1] = viaRaw(url);
      return origOpen.apply(this, args);
    };
  }

  // ---- history: the router sees the real path, the address of the page stays real ----
  function setPage(url) {
    P.pageUrl = url;
    const base = document.querySelector('base');
    if (base) base.href = url;
    P.send('navigated', { url });
  }
  // The <base> tag points at the real site, so a bare path would be resolved against it and refused.
  // Putting the proxy origin in front keeps the address on our own origin.
  function realPath(u) {
    return proxyOrigin + u.pathname + u.search + u.hash;
  }
  const nativeReplace = history.replaceState;
  ['pushState', 'replaceState'].forEach((name) => {
    const orig = history[name];
    history[name] = function (state, title, url) {
      if (url === undefined || url === null) return orig.call(this, state, title);
      let u = real(url);
      if (!u) return orig.call(this, state, title, url);
      // frameworks build addresses from location.href, which is on our origin: that is the page's own site
      if (u.origin === proxyOrigin) u = new URL(u.pathname + u.search + u.hash, new URL(P.pageUrl).origin);
      if (u.origin !== new URL(P.pageUrl).origin) {
        throw new DOMException('Cannot change the page address to another site', 'SecurityError');
      }
      orig.call(this, state, title, realPath(u));
      setPage(u.href);
    };
  });
  const syncFromLocation = () => {
    const u = new URL(P.pageUrl);
    setPage(new URL(P.pageUrl).origin + location.pathname + location.search + location.hash);
  };
  window.addEventListener('popstate', syncFromLocation);
  window.addEventListener('hashchange', syncFromLocation);
  // show the real path now so the app's router finds its route
  try {
    const first = new URL(P.pageUrl);
    nativeReplace.call(history, history.state, '', realPath(first));
  } catch (e) {
    // a sandbox without history access: the page still works without a real path
  }

  // ---- window.open ----
  const origWinOpen = window.open;
  window.open = function (url) {
    const args = Array.prototype.slice.call(arguments);
    if (url) args[0] = viaPage(url);
    return origWinOpen.apply(this, args);
  };

  // ---- links made by scripts ----
  document.addEventListener('click', (e) => {
    if (e.defaultPrevented || e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey) return;
    const a = e.target.closest && e.target.closest('a[href]');
    if (!a || a.hasAttribute('download')) return;
    const raw = a.getAttribute('href').trim();
    if (!raw || raw[0] === '#') return;
    const u = real(a.href);
    if (!u || u.origin === proxyOrigin) return;
    e.preventDefault();
    location.href = viaPage(u.href);
  });

  // ---- forms that a script built or changed ----
  function isOurs(action) {
    return action.indexOf(proxyBase) === 0;
  }
  function fixForm(form, submitter) {
    const methodAttr = (submitter && submitter.getAttribute('formmethod')) || form.getAttribute('method') || 'get';
    const actionAttr = (submitter && submitter.getAttribute('formaction')) || form.getAttribute('action') || '';
    if (isOurs(actionAttr)) return;
    const target = real(actionAttr === '' ? P.pageUrl : actionAttr);
    if (!target) return;
    const post = methodAttr.toLowerCase() === 'post';
    form.removeAttribute('target');
    if (post) {
      const to = proxyBase + '?_u=' + enc(target.href);
      if (submitter && submitter.hasAttribute('formaction')) submitter.setAttribute('formaction', to);
      form.setAttribute('action', to);
      return;
    }
    form.setAttribute('action', proxyBase);
    if (submitter) submitter.removeAttribute('formaction');
    const add = (name, value) => {
      let input = form.querySelector('input[type=hidden][name=' + name + ']');
      if (!input) {
        input = document.createElement('input');
        input.type = 'hidden';
        input.name = name;
        form.insertBefore(input, form.firstChild);
      }
      input.value = value;
    };
    add('_form', '1');
    add('_u', target.href);
  }
  document.addEventListener('submit', (e) => fixForm(e.target, e.submitter), true);
  const origSubmit = HTMLFormElement.prototype.submit;
  HTMLFormElement.prototype.submit = function () {
    fixForm(this, null);
    return origSubmit.call(this);
  };

  // ---- document.cookie: the page's view of its own cookies ----
  const jar = {};
  String(window.__POTG_COOKIES || '')
    .split(/;\s*/)
    .forEach((pair) => {
      const i = pair.indexOf('=');
      if (i > 0) jar[pair.slice(0, i)] = pair.slice(i + 1);
    });
  function cookieLine() {
    return Object.keys(jar)
      .map((k) => k + '=' + jar[k])
      .join('; ');
  }
  function pastExpiry(attrs) {
    return attrs.some((a) => {
      const m = a.trim().match(/^(max-age|expires)=(.*)$/i);
      if (!m) return false;
      if (m[1].toLowerCase() === 'max-age') return Number(m[2]) <= 0;
      const t = Date.parse(m[2]);
      return !isNaN(t) && t <= Date.now();
    });
  }
  try {
    Object.defineProperty(document, 'cookie', {
      configurable: true,
      get: cookieLine,
      set: function (line) {
        const parts = String(line).split(';');
        const eq = parts[0].indexOf('=');
        if (eq <= 0) return;
        const name = parts[0].slice(0, eq).trim();
        if (pastExpiry(parts.slice(1))) delete jar[name];
        else jar[name] = parts[0].slice(eq + 1).trim();
        // tell the server so a reload or the next request carries the cookie
        const x = new XMLHttpRequest();
        x.open('POST', proxyBase + '/cookie?_u=' + enc(P.pageUrl));
        x.send(String(line));
      },
    });
  } catch (e) {
    // document.cookie cannot be redefined here: cookies still work from the server side
  }

  P.net = { viaRaw, viaPage };
})();
