// End-to-end test of the JavaScript layer in real Chromium (Android WebView is Chromium).
//
//   node tools/test-e2e.mjs <path-to-extension-folder> [--shots <dir>]
//
// It loads the ORIGINAL extension files (background.js, dashboard.html ...) with shell/android-shim.js, and plays the
// part of the native Android side with a small mock "hub" that implements the same RPC contract as Hub.kt.
// Two pages are opened, exactly like on the phone: engine.html (background.js) and dashboard.html (the UI).
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import os from 'node:os';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const { chromium } = require('playwright');
const here = path.dirname(fileURLToPath(import.meta.url));
const SHELL = path.join(here, '..', 'shell');
const EXT = path.resolve(process.argv[2] || '');
const shotsAt = process.argv.includes('--shots') ? path.resolve(process.argv[process.argv.indexOf('--shots') + 1]) : '';
if (!fs.existsSync(path.join(EXT, 'background.js'))) { console.error('usage: node tools/test-e2e.mjs <extension folder>'); process.exit(2); }
if (shotsAt) fs.mkdirSync(shotsAt, { recursive: true });
const USER = fs.mkdtempSync(path.join(os.tmpdir(), 'nqp-user-'));
const WEBVER = JSON.parse(fs.readFileSync(path.join(EXT, 'manifest.json'), 'utf8')).version;

let pass = 0, fail = 0;
const ok = (c, m, extra) => { c ? pass++ : fail++; console.log((c ? '  ok   ' : '  FAIL ') + m + (c || extra === undefined ? '' : '  -> ' + JSON.stringify(extra))); };
const sleep = ms => new Promise(r => setTimeout(r, ms));
const until = async (f, ms = 15000, step = 100) => { const t = Date.now(); for (;;) { const v = await f(); if (v) return v; if (Date.now() - t > ms) return null; await sleep(step); } };

// ---------- fixtures: a second origin, so every request really goes through the native-http path ----------
const png = (w, h) => {
  const row = Buffer.concat([Buffer.from([0]), Buffer.alloc(w * 3, 0x5a)]), raw = Buffer.concat(Array(h).fill(row));
  const crc = b => { const v = Buffer.alloc(4); v.writeUInt32BE(zlib.crc32(b) >>> 0); return v; };
  const chunk = (t, d) => { const l = Buffer.alloc(4); l.writeUInt32BE(d.length); const td = Buffer.concat([Buffer.from(t), d]); return Buffer.concat([l, td, crc(td)]); };
  const ihdr = Buffer.alloc(13); ihdr.writeUInt32BE(w, 0); ihdr.writeUInt32BE(h, 4); ihdr[8] = 8; ihdr[9] = 2;
  return Buffer.concat([Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]), chunk('IHDR', ihdr), chunk('IDAT', zlib.deflateSync(raw)), chunk('IEND', Buffer.alloc(0))]);
};
const captured = { hook: [], tweets: [], media: [] };
let fxPort = 0;
const fx = http.createServer((req, res) => {
  const chunks = []; req.on('data', c => chunks.push(c));
  req.on('end', () => {
    const body = Buffer.concat(chunks), u = new URL(req.url, 'http://x');
    const send = (s, t, b, h = {}) => { res.writeHead(s, { 'content-type': t, ...h }); res.end(b); };
    if (u.pathname === '/article') return send(200, 'text/html; charset=utf-8', `<!doctype html><html><head><title>Fixture headline | Fixture News</title>
      <meta property="og:title" content="Fixture headline &amp; more"><meta property="og:description" content="This is the lead paragraph of the fixture article, long enough to be a lead.">
      <meta property="og:image" content="http://127.0.0.1:${fxPort}/img.png"><meta property="og:type" content="article"><meta property="article:published_time" content="2026-01-02T03:04:05Z">
      <link rel="canonical" href="http://127.0.0.1:${fxPort}/article"><link rel="shortlink" href="http://127.0.0.1:${fxPort}/a/1"></head><body><p>Body</p></body></html>`);
    if (u.pathname === '/img.png') return send(200, 'image/png', png(640, 400));
    if (u.pathname === '/hook') { captured.hook.push({ method: req.method, ct: req.headers['content-type'], hdr: req.headers['x-test'], body: body.toString() }); return send(200, 'application/json', '{}'); }
    if (u.pathname === '/xapi/2/media/upload') { captured.media.push({ ct: req.headers['content-type'], auth: req.headers.authorization, size: body.length, hasFile: body.includes(Buffer.from('name="media"')) && body.includes(Buffer.from('JFIF')) || body.includes(Buffer.from('PNG')) }); return send(200, 'application/json', '{"data":{"id":"777"}}'); }
    if (u.pathname === '/xapi/2/tweets') { captured.tweets.push({ auth: req.headers.authorization, body: JSON.parse(body.toString()) }); return send(201, 'application/json', '{"data":{"id":"123456"}}'); }
    if (u.pathname === '/tabpage') return send(200, 'text/html', '<!doctype html><title>t</title><a href="/a">one</a><a href="/b">two</a><p>hello tab</p>');
    send(404, 'text/plain', 'no');
  });
}).listen(0, '127.0.0.1');
await new Promise(r => fx.on('listening', r)); fxPort = fx.address().port;

// ---------- the "app" origin: same file layout as the Android asset loader ----------
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.json': 'application/json', '.png': 'image/png' };
const app = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x'), p = decodeURIComponent(u.pathname);
  const root = p.startsWith('/www/') ? EXT : p.startsWith('/shell/') ? SHELL : p.startsWith('/user/') ? USER : null;
  const f = root && path.join(root, p.replace(/^\/[a-z]+\//, ''));
  if (!f || !f.startsWith(root) || !fs.existsSync(f) || !fs.statSync(f).isFile()) { res.writeHead(404); return res.end(); }
  let data = fs.readFileSync(f);
  if (p === '/www/dashboard.html') {   // the same injection the native asset handler performs
    data = Buffer.from(data.toString().replace(/(<!doctype html>)/i, '$1<script src="/shell/android-shim.js"></script>')
      + '<link rel="stylesheet" href="/shell/android.css"><script src="/shell/android-ui.js"></script>');
  }
  res.writeHead(200, { 'content-type': (mime[path.extname(f)] || 'application/octet-stream') + (path.extname(f) === '.html' || path.extname(f) === '.js' ? '; charset=utf-8' : '') }); res.end(data);
}).listen(0, '127.0.0.1');
await new Promise(r => app.on('listening', r));
const BASE = 'http://127.0.0.1:' + app.address().port;

// ---------- mock native hub (same contract as Hub.kt) ----------
const wakes = [], store = new Map(), calls = [], notices = [], saved = [], tabs = new Map();
let engine, ui, ctx, nextTab = 1000, engineReady = false, pendingMsg = new Map();
const evt = (page, name, data) => page.evaluate(([n, d]) => window.__nqp.event(n, d), [name, data == null ? null : JSON.stringify(data)]).catch(() => {});
const bcast = (name, data) => { evt(engine, name, data); evt(ui, name, data); };
const rewrite = u => u.replace(/^https:\/\/api\.x\.com\//, `http://127.0.0.1:${fxPort}/xapi/`);
const aborts = new Set();

async function dispatch(role, id, method, a) {
  calls.push(method);
  switch (method) {
    case 'storage.get': { const out = {}; for (const [k, v] of store) if (!a.keys || a.keys.includes(k)) out[k] = JSON.parse(v); return out; }
    case 'storage.set': { const ch = {}; for (const [k, v] of Object.entries(a.items)) { ch[k] = k === 'cfg' ? { oldValue: store.has(k) ? JSON.parse(store.get(k)) : undefined, newValue: JSON.parse(v) } : {}; store.set(k, v); } bcast('storage', ch); return null; }
    case 'storage.remove': for (const k of a.keys) store.delete(k); bcast('storage', Object.fromEntries(a.keys.map(k => [k, {}]))); return null;
    case 'storage.clear': store.clear(); return null;
    case 'http': {
      const r = await fetch(rewrite(a.url), { method: a.method, headers: a.headers, body: a.body ? Buffer.from(a.body, 'base64') : undefined, redirect: 'follow' });
      const hdr = {}; r.headers.forEach((v, k) => { hdr[k] = v; });
      return { status: r.status, statusText: r.statusText, headers: hdr, url: r.url, body: Buffer.from(await r.arrayBuffer()).toString('base64') };
    }
    case 'http.cancel': aborts.add(a.rid); return null;
    case 'msg.send': {
      if (!engineReady) throw new Error('The background engine is not running yet.');
      const mid = 'm' + Math.random().toString(36).slice(2);
      const p = new Promise(r => pendingMsg.set(mid, r));
      evt(engine, 'msg', { mid, message: JSON.parse(a.message) });
      return await p;
    }
    case 'msg.reply': pendingMsg.get(a.mid)?.(JSON.parse(a.response)); pendingMsg.delete(a.mid); return null;
    case 'notify': notices.push(a); return null;
    case 'engine.ready': engineReady = true; return null;
    case 'engine.wake': wakes.push(a.on); return null;
    case 'file.save': saved.push(a); return null;
    case 'file.write': fs.writeFileSync(path.join(USER, a.name), a.text); return null;
    case 'env.read': return { names: [] };
    case 'x.status': return { loggedIn: false };
    case 'app.info': return { shell: 'test', shellCode: 1, web: WEBVER, overlay: false, updateUrl: 'https://example.invalid/latest.json', autoCheck: true, keepAlive: true };
    case 'update.state': return null;
    case 'tabs.create': {
      const page = await ctx.newPage(), id2 = nextTab++, t = { id: id2, url: a.url, status: 'loading', active: false, discarded: false, windowId: 1, page };
      tabs.set(id2, t);
      page.on('load', () => { t.url = page.url(); t.status = 'complete'; evt(engine, 'tab', { id: id2, change: { status: 'complete', url: t.url }, tab: { id: id2, url: t.url, status: 'complete' } }); });
      page.goto(a.url).catch(() => {});
      return { id: id2, url: a.url, status: 'loading', active: false, windowId: 1 };
    }
    case 'tabs.update': { const t = tabs.get(a.id); if (t && a.url) { t.status = 'loading'; t.page.goto(a.url).catch(() => {}); } return t ? { id: t.id, url: t.url } : null; }
    case 'tabs.remove': for (const i of a.ids) { await tabs.get(i)?.page.close().catch(() => {}); tabs.delete(i); } return null;
    case 'tabs.list': return [...tabs.values()].map(({ page, ...t }) => t);
    case 'tabs.get': { const t = tabs.get(a.id); if (!t) throw new Error('No tab with id ' + a.id); const { page, ...r } = t; return r; }
    case 'tabs.exec': {
      const t = tabs.get(a.id); if (!t) throw new Error('No tab with id: ' + a.id);
      try { return { result: await t.page.evaluate(`(async()=>{const __r=await (${a.code}).apply(null, ${a.args});return __r===undefined?null:__r})()`) }; }
      catch (e) { throw new Error(e.message.split('\n')[0]); }
    }
    default: throw new Error('mock hub: unhandled ' + method);
  }
}

const browser = await chromium.launch();
ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, isMobile: true, hasTouch: true });
await ctx.exposeBinding('__hub', async ({ page }, role, id, method, args) => {
  let ok = true, out;
  try { out = await dispatch(role, id, method, args === 'null' ? {} : JSON.parse(args)); } catch (e) { ok = false; out = { message: e.message }; }
  page.evaluate(([i, k, j]) => window.__nqp.reply(i, k, j), [id, ok, out === undefined || out === null ? null : JSON.stringify(out)]).catch(() => {});
});
await ctx.addInitScript(() => {
  if (!/\/(engine|dashboard)\.html$/.test(location.pathname)) return;
  const role = /engine\.html$/.test(location.pathname) ? 'engine' : 'ui';
  window.NQPNative = { boot: () => JSON.stringify({ shell: 'test', shellCode: 1, web: window.__WEBVER__ }), call: (id, m, a) => window.__hub(role, id, m, a) };
});
await ctx.addInitScript(v => { window.__WEBVER__ = v; }, WEBVER);

const errors = [];
const watch = (p, n) => { p.on('pageerror', e => errors.push(n + ': ' + e.message)); p.on('console', m => { if (m.type() === 'error') errors.push(n + ' console: ' + m.text()); }); };

console.log('Engine (background.js in a page)');
engine = await ctx.newPage(); watch(engine, 'engine');
await engine.goto(BASE + '/shell/engine.html');
ok(await until(() => engineReady, 5000), 'engine.html boots the original background.js and reports ready');
ok(await engine.evaluate(() => typeof h === 'function' && typeof pull === 'function' && typeof clickPost === 'function'), 'background.js globals (h, pull, clickPost) are defined');
ok(await engine.evaluate(() => chrome.runtime.getManifest().version) === WEBVER, 'chrome.runtime.getManifest().version = ' + WEBVER);

console.log('UI (dashboard.html with the shim injected)');
ui = await ctx.newPage(); watch(ui, 'ui');
await ui.goto(BASE + '/www/dashboard.html');
await ui.waitForSelector('#list', { timeout: 10000 });
const st = await ui.evaluate(() => chrome.runtime.sendMessage({ type: 'state' }));
ok(st && st.cfg && st.cfg.build && st.cfg.build.maxLen === 280, 'UI -> engine message round-trip returns the default state');
ok(await ui.evaluate(() => !!document.querySelector('#nqpAppBtn')), 'Android "App" button is added to the header');
ok(await ui.evaluate(() => getComputedStyle(document.querySelector('#keeperBox')).display === 'none'), 'desktop-only keeper options are hidden');

console.log('Adding an article (cross-origin fetch through the native HTTP path)');
const art = `http://127.0.0.1:${fxPort}/article`;
const add = await ui.evaluate(u => chrome.runtime.sendMessage({ type: 'add', urls: [u], draft: true }), art);
ok(add && add.n === 1, 'article added', add);
const s2 = await ui.evaluate(() => chrome.runtime.sendMessage({ type: 'state' }));
const it = s2.q[0];
ok(it && /Fixture headline/.test(it.text) && /\/a\/1/.test(it.text), 'post text built from the page (title + lead + short link)', it && it.text);
ok(it && it.info && it.info.image && it.thumb, 'article photo downloaded and thumbnailed (OffscreenCanvas path)');
ok(await until(() => ui.evaluate(() => /Fixture headline/.test(document.querySelector('#list').innerText)), 5000), 'storage.onChanged made the dashboard show the new post');

console.log('Publishing: webhook');
await ui.evaluate(async ([u]) => {
  const s = await chrome.runtime.sendMessage({ type: 'state' });
  await chrome.runtime.sendMessage({ type: 'saveCfg', cfg: { ...s.cfg, post: { ...s.cfg.post, method: 'webhook', hook: { ...s.cfg.post.hook, url: u, headerName: 'x-test', headerValue: 'yes' } } } });
}, [`http://127.0.0.1:${fxPort}/hook`]);
const pa = await ui.evaluate(id => chrome.runtime.sendMessage({ type: 'postAnyway', id }), it.id);
ok(pa && pa.ok, 'postAnyway accepted', pa);
ok(await until(() => captured.hook.length, 20000), 'webhook received the POST');
const hk = captured.hook[0] || {};
ok(hk.method === 'POST' && /json/.test(hk.ct) && hk.hdr === 'yes' && /Fixture headline/.test(hk.body), 'webhook body, content-type and custom header are intact', hk);
ok(await until(async () => (await ui.evaluate(() => chrome.runtime.sendMessage({ type: 'state' }))).q.length === 0, 10000), 'post left the queue and went to history');

console.log('Publishing: X API with a photo (multipart FormData through native HTTP)');
await ui.evaluate(async ([a]) => {
  const c = (await chrome.runtime.sendMessage({ type: 'state' })).cfg;
  await chrome.runtime.sendMessage({ type: 'saveCfg', cfg: { ...c, post: { ...c.post, method: 'xapi', xapi: { ...c.post.xapi, accessToken: 'TOKEN123' } } } });
  await chrome.runtime.sendMessage({ type: 'add', urls: [a], draft: true, force: true });
}, [art]);
const it2 = (await ui.evaluate(() => chrome.runtime.sendMessage({ type: 'state' }))).q[0];
await ui.evaluate(id => chrome.runtime.sendMessage({ type: 'postAnyway', id }), it2.id);
ok(await until(() => captured.tweets.length, 25000), 'X API tweet request arrived');
ok(captured.media.length === 1 && /^multipart\/form-data; boundary=/.test(captured.media[0].ct) && captured.media[0].auth === 'Bearer TOKEN123' && captured.media[0].size > 500, 'photo upload is multipart with bearer token', captured.media[0]);
ok(captured.tweets[0] && captured.tweets[0].body.media?.media_ids?.[0] === '777' && /Fixture headline/.test(captured.tweets[0].body.text), 'tweet carries text and the uploaded media id', captured.tweets[0]);

console.log('Virtual tabs: chrome.tabs + chrome.scripting.executeScript with the real in-page functions');
const tabRes = await engine.evaluate(async url => {
  const t = await chrome.tabs.create({ url, active: false });
  await tabDone(t.id);                                                     // background.js's own helper, driven by chrome.tabs.onUpdated
  const [{ result }] = await chrome.scripting.executeScript({ target: { tabId: t.id }, func: collectDom, args: [0] });   // the real function, serialised
  const found = await chrome.tabs.query({ url: ['http://127.0.0.1/*'] });
  const bad = await chrome.scripting.executeScript({ target: { tabId: t.id }, func: () => { throw new Error('boom'); } }).then(() => 'no error', e => e.message);
  await chrome.tabs.remove(t.id);
  return { html: result.html.includes('hello tab'), url: result.url, listed: found.length, bad };
}, `http://127.0.0.1:${fxPort}/tabpage`);
ok(tabRes.html && /tabpage/.test(tabRes.url), 'collectDom ran inside the tab and returned the rendered page', tabRes);
ok(tabRes.listed === 1, 'chrome.tabs.query matches url patterns', tabRes);
ok(/boom/.test(tabRes.bad), 'errors thrown inside the page reject executeScript', tabRes);

console.log('Alarms and other plumbing');
ok(wakes.length > 0 && wakes.at(-1) === false, 'nothing scheduled: engine does not ask native to keep the CPU awake', wakes);
await engine.evaluate(async () => { const { cfg } = await chrome.storage.local.get('cfg'); await chrome.storage.local.set({ cfg: { ...cfg, auto: true } }); });
ok(await until(() => wakes.at(-1) === true, 3000), 'auto-post on: engine asks native to hold the CPU awake', wakes);
ok(await engine.evaluate(() => new Promise(r => { chrome.alarms.create('t', { delayInMinutes: 0.001 }); chrome.alarms.onAlarm.addListener(a => a.name === 't' && r(true)); __nqp.event('tick', null); setTimeout(() => { __nqp.event('tick', null); }, 200); setTimeout(() => r(false), 5000); })), 'chrome.alarms fire (also when native pings "tick")');
await ui.evaluate(() => document.querySelector('#expCfg').click());
ok(await until(() => saved.length, 4000) && saved[0].name === 'queue-poster-settings.json', 'Export button saves through native file.save (blob download interception)', saved[0] && saved[0].name);
ok(await ui.evaluate(() => chrome.runtime.sendMessage({ type: 'nope-unknown' }).then(r => typeof r, e => 'err')) !== 'err', 'unknown messages do not hang');

if (shotsAt) {
  await ui.evaluate(() => scrollTo(0, 0)); await ui.screenshot({ path: path.join(shotsAt, 'queue.png') });
  await ui.click('#nqpAppBtn'); await sleep(400); await ui.screenshot({ path: path.join(shotsAt, 'app-dialog.png') });
  await ui.click('#nqpAppDlg .top button'); await ui.click('nav [data-t=publish]'); await sleep(300); await ui.screenshot({ path: path.join(shotsAt, 'publishing.png') });
}

const realErrors = errors.filter(e => !/Failed to load resource|favicon|net::ERR/.test(e));
ok(realErrors.length === 0, 'no uncaught JS errors in either page', realErrors);
console.log(`\n${pass} passed, ${fail} failed`);
await browser.close(); fx.close(); app.close();
process.exit(fail ? 1 : 0);
