(function () {
  if (window.__potg) return;
  const P = (window.__potg = { modules: {}, cfg: {}, pageUrl: window.__POTG_PAGE_URL });

  const remote = !!window.__POTG_REMOTE;
  const report = remote && typeof window.__potgReport === 'function' ? window.__potgReport : null;
  // messaging. A page opened outside the tester (a popup, a new tab) has no tester to talk to.
  const framed = !remote && window.parent !== window;
  P.send = (type, payload) => {
    if (report) {
      report(JSON.stringify({ type, payload }));
    } else if (framed) {
      window.parent.postMessage({ source: 'potg', type, payload }, '*');
    }
  };

  function dispatch(m) {
    if (!m || m.source !== 'potg') return;
    if (m.type === 'config') {
      P.cfg = m.payload || {};
      Object.values(P.modules).forEach((mod) => mod.apply && mod.apply(P.cfg));
    } else {
      Object.values(P.modules).forEach((mod) => mod.onMessage && mod.onMessage(m));
    }
  }
  if (remote) {
    P.receive = dispatch;
  }

  window.addEventListener('message', (e) => {
    if (!framed || e.source !== window.parent) return; // only our Angular app may talk to us
    dispatch(e.data);
  });

  // #fragment links: <base> points at the real site, so href="#top" would leave the proxy
  if (framed) {
    document.addEventListener('click', (e) => {
      if (e.defaultPrevented) return;
      const a = e.target.closest && e.target.closest('a[href^="#"]');
      if (!a) return;
      e.preventDefault();
      const id = decodeURIComponent(a.getAttribute('href').slice(1));
      const el = id ? document.getElementById(id) || document.getElementsByName(id)[0] : document.documentElement;
      if (el) el.scrollIntoView();
    });
  }

  // ready
  // status is the site's own HTTP status: 403 or 503 usually means a bot check
  const ready = () => P.send('ready', { url: P.pageUrl || location.href, status: window.__POTG_STATUS || 200 });
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', ready);
  else ready();
})();
