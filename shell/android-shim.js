// android-shim.js: lets the Chrome extension's own, unmodified code run inside Android WebViews.
//
// It is loaded FIRST on every page the app shows:
//   * dashboard.html  (role "ui":     the screen the person sees)       - injected by the native asset handler
//   * engine.html     (role "engine": background.js, runs in a service)  - listed in engine.html
//
// It defines the small part of the `chrome.*` API that the extension uses and forwards everything that a
// WebView cannot do by itself (storage shared between pages, cross-site fetch, tabs, notifications...) to the
// native side through ONE generic call: NQPNative.call(id, method, argsJson) -> __nqp.reply(id, ok, json).
// Large payloads travel as raw JSON strings so the native side never has to parse them.
(() => {
  'use strict';
  const N = window.NQPNative;
  if (!N) { console.error('[nqp] NQPNative is missing: not running inside the Android app'); return; }

  const ORIGIN = location.origin;                       // https://appassets.androidplatform.net
  const ROLE = /\/engine\.html$/.test(location.pathname) ? 'engine' : 'ui';
  const BOOT = JSON.parse(N.boot());                    // { shell, shellCode, web, ... }

  // ---------- native call plumbing ----------
  let seq = 0;
  const pend = new Map(), EV = {};
  const rpc = (method, args) => new Promise((res, rej) => {
    const id = ROLE[0] + (++seq).toString(36);
    pend.set(id, { res, rej });
    try { N.call(id, method, JSON.stringify(args === undefined ? null : args)); } catch (e) { pend.delete(id); rej(e); }
  });
  const on = (name, fn) => (EV[name] = EV[name] || []).push(fn);
  const nqp = window.__nqp = {
    role: ROLE, boot: BOOT, rpc, on,
    reply(id, ok, json) {
      const p = pend.get(id); if (!p) return;
      pend.delete(id);
      const v = json == null ? undefined : JSON.parse(json);
      if (ok) p.res(v); else p.rej(new Error((v && v.message) || String(v)));
    },
    event(name, json) {
      const d = json == null ? undefined : JSON.parse(json);
      for (const f of EV[name] || []) { try { f(d); } catch (e) { console.error('[nqp] event ' + name, e); } }
    },
  };

  // ---------- helpers ----------
  const mkEvent = () => {
    const l = new Set();
    return { addListener: f => void l.add(f), removeListener: f => void l.delete(f), hasListener: f => l.has(f), _each: fn => [...l].forEach(fn) };
  };
  const fire = (ev, ...a) => ev._each(f => { try { f(...a); } catch (e) { console.error('[nqp] listener', e); } });
  const toB64 = u8 => { let s = ''; for (let i = 0; i < u8.length; i += 0x8000) s += String.fromCharCode.apply(null, u8.subarray(i, i + 0x8000)); return btoa(s); };
  const fromB64 = s => { const b = atob(s), u = new Uint8Array(b.length); for (let i = 0; i < b.length; i++) u[i] = b.charCodeAt(i); return u; };
  nqp.toB64 = toB64;

  // Chrome match patterns ("https://x.com/*", "<all_urls>") -> RegExp
  const esc = s => s.replace(/[.+?^${}()|[\]\\]/g, '\\$&');
  const patRx = p => {
    if (p === '<all_urls>') return /^https?:\/\//;
    const m = /^(\*|https?):\/\/([^/]*)(\/.*)$/.exec(p);
    if (!m) return /$^/;
    const host = m[2] === '*' ? '[^/]+' : m[2].startsWith('*.') ? '(?:[^/]+\\.)?' + esc(m[2].slice(2)) : esc(m[2]);
    return new RegExp('^' + (m[1] === '*' ? 'https?' : m[1]) + '://' + host + '(?::\\d+)?' + esc(m[3]).replace(/\*/g, '.*') + '$');   // like Chrome: any port matches
  };

  // ---------- chrome.storage ----------
  // Values are JSON.stringify-ed here so the native side stores and returns them verbatim.
  const storage = {
    local: {
      async get(keys) {
        const names = keys == null ? null : typeof keys === 'string' ? [keys] : Array.isArray(keys) ? keys : Object.keys(keys);
        const out = await rpc('storage.get', { keys: names });              // { key: <json> }
        if (keys && typeof keys === 'object' && !Array.isArray(keys)) return { ...keys, ...out };
        return out;
      },
      async set(o) {
        const items = {};
        for (const [k, v] of Object.entries(o || {})) if (v !== undefined) items[k] = JSON.stringify(v);
        await rpc('storage.set', { items });
      },
      async remove(k) { await rpc('storage.remove', { keys: [].concat(k) }); },
      async clear() { await rpc('storage.clear'); },
    },
    onChanged: mkEvent(),
  };
  on('storage', ch => fire(storage.onChanged, ch, 'local'));

  // ---------- chrome.runtime ----------
  const FILES_IN_USER = /^(\.env|prompts\.json)$/;       // files the person owns live outside the (updatable) code bundle
  const runtime = {
    id: 'queue-poster.android',
    get lastError() { return undefined; },
    getURL: p => { p = String(p || '').replace(/^\/+/, ''); return ORIGIN + (FILES_IN_USER.test(p) ? '/user/' : '/www/') + p; },
    getManifest: () => ({ name: 'Queue Poster', version: BOOT.web, manifest_version: 3 }),
    getPlatformInfo: async () => ({ os: 'android', arch: 'arm', nacl_arch: 'arm' }),
    sendMessage: async m => rpc('msg.send', { message: JSON.stringify(m) }),
    sendNativeMessage: async (_host, msg) => {
      if (msg && msg.cmd === 'savePrompts') { await rpc('file.write', { name: 'prompts.json', text: JSON.stringify(msg.data, null, 2) }); return { ok: true }; }
      if (msg && msg.cmd === 'start') return { ok: false, message: 'There is no separate server on Android: Queue Poster runs inside the app.' };
      throw new Error('Native host not found');
    },
    onMessage: mkEvent(), onInstalled: mkEvent(), onStartup: mkEvent(),
  };
  // the dashboard asks the engine; the engine's listener answers (same contract as Chrome: return true = async)
  on('msg', ({ mid, message }) => {
    let done = false, wait = false;
    const send = r => { if (done) return; done = true; rpc('msg.reply', { mid, response: JSON.stringify(r === undefined ? null : r) }).catch(() => {}); };
    runtime.onMessage._each(f => { try { if (f(message, { id: runtime.id }, send) === true) wait = true; } catch (e) { send({ error: e.message }); } });
    if (!wait) send(undefined);
  });

  // ---------- chrome.alarms (the native service also pings 'tick' every 30 s so a throttled WebView catches up) ----------
  const defs = new Map();
  const alarms = {
    create(name, o = {}) {
      const period = (o.periodInMinutes || 0) * 6e4, first = (o.delayInMinutes != null ? o.delayInMinutes * 6e4 : period) || 6e4;
      defs.set(name, { period, next: Date.now() + first });
    },
    clear: async n => defs.delete(n),
    onAlarm: mkEvent(),
  };
  const pump = () => {
    const now = Date.now();
    for (const [name, a] of [...defs]) {
      if (a.next > now) continue;
      if (a.period) a.next = now + a.period; else defs.delete(name);
      fire(alarms.onAlarm, { name, scheduledTime: now });
    }
  };
  if (ROLE === 'engine') { setInterval(pump, 15000); on('tick', pump); }

  // ---------- notifications, menus, windows, side panel (only what the extension touches) ----------
  const notifications = { create: (o, cb) => { rpc('notify', { title: o.title || 'Queue Poster', message: o.message || '' }).catch(() => {}); cb && cb(''); } };
  const contextMenus = { create: (_o, cb) => cb && cb(), removeAll: cb => cb && cb(), onClicked: mkEvent() };
  const windows = { getCurrent: async () => ({ id: 1 }), update: async () => ({}) };
  const sidePanel = { open: async () => {} };

  // ---------- chrome.tabs / chrome.scripting: tabs are hidden WebViews owned by the native side ----------
  const tabs = {
    onUpdated: mkEvent(),
    create: o => rpc('tabs.create', { url: o.url, active: !!o.active }),
    update: (id, o = {}) => rpc('tabs.update', { id, url: o.url }),
    remove: id => rpc('tabs.remove', { ids: [].concat(id) }),
    reload: id => rpc('tabs.reload', { id }),
    get: id => rpc('tabs.get', { id }),
    query: async (q = {}) => {
      const all = await rpc('tabs.list'), rx = q.url == null ? null : [].concat(q.url).map(patRx);
      return all.filter(t => (!rx || rx.some(r => r.test(t.url || ''))) && (q.active == null || t.active === q.active));
    },
    sendMessage: async () => undefined,                  // the x.com side panel (a content script) does not exist on Android
  };
  on('tab', ev => fire(tabs.onUpdated, ev.id, ev.change, ev.tab));
  const scripting = {
    // Same contract as Chrome: run `func(...args)` inside the page and hand back [{ result }].
    async executeScript({ target, func, args = [] }) {
      const r = await rpc('tabs.exec', { id: target.tabId, code: '(' + func.toString() + ')', args: JSON.stringify(args) });
      return [{ frameId: 0, result: r == null ? undefined : r.result }];
    },
  };

  Object.defineProperty(window, 'chrome', { value: { runtime, storage, alarms, notifications, contextMenus, windows, sidePanel, tabs, scripting }, configurable: true, writable: true });
  // background.js starts with importScripts(...); on a normal page engine.html already loaded those files in order
  window.importScripts = () => {};

  // ---------- fetch: cross-site requests go through the native HTTP client (an extension is not bound by CORS; a page is) ----------
  const pageFetch = window.fetch.bind(window);
  const abortErr = s => (s && s.reason) || new DOMException('The operation was aborted.', 'AbortError');
  window.fetch = async function (input, init = {}) {
    const req = input instanceof Request ? input : null;
    const url = new URL(req ? req.url : String(input), location.href);
    if (url.origin === ORIGIN || !/^https?:$/.test(url.protocol)) return pageFetch(input, init);

    const method = String(init.method || (req && req.method) || 'GET').toUpperCase();
    const headers = {};
    new Headers(init.headers || (req && req.headers) || {}).forEach((v, k) => { headers[k] = v; });
    let body = init.body !== undefined ? init.body : (req && method !== 'GET' && method !== 'HEAD' ? await req.clone().arrayBuffer() : undefined);
    let b64 = null;
    if (body != null && method !== 'GET' && method !== 'HEAD') {
      const r = new Response(body);                                       // the browser itself serialises FormData / Blob / URLSearchParams
      const ct = r.headers.get('content-type');
      if (ct && !headers['content-type']) headers['content-type'] = ct;
      b64 = toB64(new Uint8Array(await r.arrayBuffer()));
    }
    const signal = init.signal || (req && req.signal);
    if (signal && signal.aborted) throw abortErr(signal);

    const rid = 'h' + (++seq).toString(36) + Math.random().toString(36).slice(2, 6);
    const call = rpc('http', { rid, url: url.href, method, headers, body: b64, timeout: 120000 })
      .catch(e => { throw new TypeError(e.message || 'Failed to fetch'); });          // what a failed fetch looks like in Chrome
    let off = () => {}, res;
    if (signal) {
      const gone = new Promise((_, rej) => {
        const f = () => { rpc('http.cancel', { rid }).catch(() => {}); rej(abortErr(signal)); };
        signal.addEventListener('abort', f, { once: true });
        off = () => signal.removeEventListener('abort', f);
      });
      gone.catch(() => {}); call.catch(() => {});
      try { res = await Promise.race([call, gone]); } finally { off(); }
    } else res = await call;

    const nobody = res.status < 200 || [204, 205, 304].includes(res.status);
    const h = new Headers();
    for (const [k, v] of Object.entries(res.headers || {})) { try { h.append(k, v); } catch { /* header value the browser refuses */ } }
    const out = new Response(nobody || !res.body ? null : fromB64(res.body), { status: Math.min(599, Math.max(200, res.status)), statusText: res.statusText || '', headers: h });
    Object.defineProperty(out, 'url', { value: res.url || url.href });
    return out;
  };

  // ---------- start-up (engine only): behave like a freshly started extension worker ----------
  // The CPU only has to be kept awake while something is scheduled (auto-post, a site to pull, a feed to poll).
  const needsWake = c => !!(c && (c.auto || (c.sites || []).some(s => s && s.on) || (c.feeds || []).length));
  let wakeSent = null;
  const reportWake = c => { const w = needsWake(c); if (w !== wakeSent) { wakeSent = w; rpc('engine.wake', { on: w }).catch(() => {}); } };
  nqp.engineReady = () => {
    storage.onChanged.addListener(ch => { if (ch.cfg && ch.cfg.newValue) reportWake(ch.cfg.newValue); });
    setTimeout(() => {
      fire(runtime.onStartup);
      rpc('engine.ready').catch(() => {});
      storage.local.get('cfg').then(r => reportWake(r.cfg)).catch(() => {});
    }, 0);
  };
})();
