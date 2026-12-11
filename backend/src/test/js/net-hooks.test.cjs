// Runs sim/00-core.js and sim/05-net.js in jsdom.
// Usage: NODE_PATH=<folder with node_modules/jsdom> node net-hooks.test.cjs
const { JSDOM, VirtualConsole } = require('jsdom');
const fs = require('fs');
const path = require('path');

const sim = path.join(__dirname, '../../main/resources/sim/');
const bundle = ['00-core.js', '05-net.js'].map((f) => fs.readFileSync(sim + f, 'utf8')).join('\n');
const real = 'https://www.example.com/questions/1?tab=new';
const html = `<!doctype html><html><head><base href="${real}"><script>window.__POTG_PAGE_URL=${JSON.stringify(real)};window.__POTG_STATUS=403;window.__POTG_COOKIES="seed=1";\n${bundle}</script></head><body>
<form id="post" method="post" action="/login"><input name="u"><button id="b2" formaction="https://www.example.com/alt">x</button></form>
<form id="get" action="/search"><input name="q"></form>
<form id="done" method="post" action="http://localhost:8080/api/proxy?_u=x"></form>
<a id="dyn" href="/other">other</a></body></html>`;

const calls = { fetch: [], xhr: [], open: [] };
const vc = new VirtualConsole();
vc.on('jsdomError', () => {});
const dom = new JSDOM(html, {
  url: 'http://localhost:8080/api/proxy?_u=' + encodeURIComponent(real),
  runScripts: 'dangerously',
  virtualConsole: vc,
  beforeParse(w) {
    w.fetch = (i) => {
      calls.fetch.push(typeof i === 'string' ? i : i.url);
      return Promise.resolve();
    };
    w.XMLHttpRequest.prototype.open = function (m, u) {
      calls.xhr.push(m + ' ' + u);
    };
    w.XMLHttpRequest.prototype.send = function () {};
    w.open = (u) => {
      calls.open.push(u);
      return null;
    };
  },
});
const w = dom.window;
const d = w.document;
let fails = 0;
const ok = (name, cond, got) => {
  if (!cond) fails++;
  console.log((cond ? 'ok   ' : 'FAIL ') + name + (cond ? '' : '  got: ' + JSON.stringify(got)));
};
const proxy = 'http://localhost:8080/api/proxy';

ok('router sees the real path', w.location.pathname === '/questions/1' && w.location.search === '?tab=new', w.location.href);
w.fetch('/api/items?id=2');
ok('own API fetch goes through /api/r', calls.fetch[0] === 'http://localhost:8080/api/r/https/www.example.com/api/items?id=2', calls.fetch);
w.fetch('https://api.example.com/v1');
ok('same-site API host too', calls.fetch[1] === 'http://localhost:8080/api/r/https/api.example.com/v1', calls.fetch);
w.fetch('https://cdn.thirdparty.net/x.json');
ok('third party left alone', calls.fetch[2] === 'https://cdn.thirdparty.net/x.json', calls.fetch);
const x = new w.XMLHttpRequest();
x.open('POST', 'data.json');
ok('XHR rewritten', calls.xhr[0] === 'POST http://localhost:8080/api/r/https/www.example.com/questions/data.json', calls.xhr);
w.history.pushState({}, '', '/questions/2#c');
ok('pushState keeps real path', w.location.pathname === '/questions/2' && w.location.hash === '#c', w.location.href);
ok('page url follows it', w.__potg.pageUrl === 'https://www.example.com/questions/2#c', w.__potg.pageUrl);
ok('base follows it', d.querySelector('base').href === 'https://www.example.com/questions/2#c', d.querySelector('base').href);
let threw = false;
try {
  w.history.pushState({}, '', 'https://evil.org/x');
} catch (e) {
  threw = true;
}
ok('cross-origin pushState refused', threw, threw);
w.open('/popup');
ok('window.open goes through the proxy', calls.open[0] === proxy + '?_u=' + encodeURIComponent('https://www.example.com/popup'), calls.open);

const post = d.getElementById('post');
post.dispatchEvent(new w.Event('submit', { bubbles: true, cancelable: true }));
ok('scripted POST form action proxied', post.getAttribute('action') === proxy + '?_u=' + encodeURIComponent('https://www.example.com/login'), post.getAttribute('action'));
const ev = new w.Event('submit', { bubbles: true, cancelable: true });
Object.defineProperty(ev, 'submitter', { value: d.getElementById('b2') });
post.dispatchEvent(ev);
ok('formaction button proxied', d.getElementById('b2').getAttribute('formaction') === proxy + '?_u=' + encodeURIComponent('https://www.example.com/alt'), d.getElementById('b2').getAttribute('formaction'));
const get = d.getElementById('get');
try {
  get.submit();
} catch (e) {
  // jsdom does not implement navigation
}
ok('form.submit() GET gets hidden fields',
  get.getAttribute('action') === proxy &&
    get.querySelector('input[name=_u]').value === 'https://www.example.com/search' &&
    get.querySelector('input[name=_form]').value === '1', get.outerHTML);
const done = d.getElementById('done');
done.dispatchEvent(new w.Event('submit', { bubbles: true }));
ok('server-rewritten form untouched', done.getAttribute('action') === proxy + '?_u=x', done.getAttribute('action'));

ok('cookie seeded by server', d.cookie === 'seed=1', d.cookie);
d.cookie = 'consent=yes; path=/; domain=.example.com';
ok('cookie write visible', d.cookie === 'seed=1; consent=yes', d.cookie);
ok('cookie copied to server', calls.xhr.some((c) => c.startsWith('POST ' + proxy + '/cookie?_u=')), calls.xhr);
d.cookie = 'seed=; max-age=0';
ok('cookie delete', d.cookie === 'consent=yes', d.cookie);

console.log(fails ? fails + ' FAILED' : 'all passed');
process.exit(fails ? 1 : 0);
