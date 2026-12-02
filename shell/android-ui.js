// android-ui.js: the few screens that only exist on Android, added on top of the unchanged dashboard:
// "App" button in the header -> versions + updates, X login, background running, .env keys.
// Also makes the dashboard's "Export" buttons (blob downloads) save into the phone's Downloads folder.
(() => {
  'use strict';
  const nqp = window.__nqp;
  if (!nqp || nqp.role !== 'ui') return;
  const { rpc } = nqp;
  const $ = (s, r = document) => r.querySelector(s);
  const h = (tag, attrs = {}, ...kids) => {
    const e = document.createElement(tag);
    for (const [k, v] of Object.entries(attrs)) {
      if (v == null || v === false) continue;                       // absent boolean attribute
      if (k === 'class') e.className = v;
      else if (k.startsWith('on')) e[k] = v;
      else if (k === 'checked') e.checked = !!v;
      else e.setAttribute(k, v === true ? '' : v);
    }
    for (const c of kids.flat()) e.append(c instanceof Node ? c : document.createTextNode(String(c)));
    return e;
  };

  // ---------- toast ----------
  const toastEl = h('div', { id: 'nqpToast' });
  let toastT = 0;
  const toast = m => { toastEl.textContent = m; toastEl.style.display = 'block'; clearTimeout(toastT); toastT = setTimeout(() => (toastEl.style.display = 'none'), 3500); };

  // ---------- downloads: <a download href=blob:...> would do nothing in a WebView ----------
  const realClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (this.download && /^blob:/.test(this.href)) {
      const name = this.download;
      fetch(this.href).then(r => r.blob()).then(async b => {
        await rpc('file.save', { name, mime: b.type || 'application/octet-stream', b64: nqp.toB64(new Uint8Array(await b.arrayBuffer())) });
        toast('Saved to Downloads/QueuePoster: ' + name);
      }).catch(e => toast('Could not save: ' + e.message));
      return;
    }
    return realClick.apply(this, arguments);
  };

  // ---------- the "App" dialog ----------
  const dlg = h('div', { id: 'nqpAppDlg', onclick: e => { if (e.target === dlg) dlg.classList.remove('open'); } });
  const sheet = h('div', { class: 'sheet' });
  dlg.append(sheet);
  const btn = h('button', { id: 'nqpAppBtn', type: 'button', title: 'App, updates and X login', 'aria-label': 'App and updates' }, 'App', h('i', { class: 'dot' }));

  const state = { upd: null, busy: '' };
  const fmt = i => i ? `v${i.version || i.versionName}${i.notes ? '\n' + i.notes : ''}` : '';

  async function render() {
    const [info, x, env] = await Promise.all([rpc('app.info'), rpc('x.status').catch(() => ({})), rpc('env.read').catch(() => ({ names: [] }))]);
    const u = state.upd;
    btn.classList.toggle('upd', !!(u && (u.web || u.apk)));
    const bar = (t, ...c) => [h('h2', {}, t), ...c];
    sheet.replaceChildren(
      h('div', { class: 'top' }, h('b', {}, 'Queue Poster on Android'), h('button', { onclick: () => dlg.classList.remove('open') }, 'Close')),
      h('div', { class: 'sub' }, `App ${info.shell} (build ${info.shellCode}) · code ${info.web}${info.overlay ? ' (updated over the air)' : ' (built in)'}`),

      ...bar('Updates',
        info.updateUrl ? h('div', { class: 'row' },
          h('button', { class: 'primary', disabled: !!state.busy, onclick: () => act('check') }, state.busy === 'check' ? 'Checking…' : 'Check for updates'),
          u && u.web ? h('button', { class: 'primary', disabled: !!state.busy, onclick: () => act('web') }, state.busy === 'web' ? 'Updating…' : `Update code to v${u.web.version}`) : '',
          u && u.apk ? h('button', { class: 'primary', disabled: !!state.busy, onclick: () => act('apk') }, state.busy === 'apk' ? 'Downloading…' : `Install app v${u.apk.versionName}`) : '',
        ) : h('div', { class: 'sub' }, 'No update address is set in this build. Set QP_UPDATE_URL in gradle.properties (see README).'),
        u ? h('pre', {}, u.error ? 'Update check failed: ' + u.error
          : (u.web || u.apk) ? [u.web ? 'Code ' + fmt(u.web) : '', u.apk ? 'App ' + fmt(u.apk) : ''].filter(Boolean).join('\n\n')
          : 'You have the latest version.') : '',
        h('div', { class: 'row' }, h('label', {}, h('input', { type: 'checkbox', checked: !!info.autoCheck, onchange: e => rpc('app.setAutoCheck', { on: e.target.checked }) }), ' Check automatically once a day')),
      ),

      ...bar('X account',
        h('div', { class: 'sub' }, x.loggedIn ? 'Logged in to x.com. "Browser" publishing can post as this account.' : 'Not logged in. Only needed for the "Browser" publishing method (X API and Webhook do not need it).'),
        h('div', { class: 'row' },
          h('button', { class: 'primary', onclick: () => rpc('x.login') }, x.loggedIn ? 'Open X again' : 'Log in to X'),
          x.loggedIn ? h('button', { class: 'danger', onclick: async () => { await rpc('x.logout'); toast('Logged out of X'); render(); } }, 'Log out') : ''),
        h('small', {}, 'Tip: use your X username and password. "Sign in with Google/Apple" is refused inside app browsers.')),

      ...bar('Running in the background',
        h('div', { class: 'sub' }, 'Auto-post needs the app engine to stay awake. Android may stop it to save battery unless you allow it.'),
        h('div', { class: 'row' },
          h('label', {}, h('input', { type: 'checkbox', checked: !!info.keepAlive, onchange: e => rpc('app.setKeepAlive', { on: e.target.checked }) }), ' Keep running (shows a small notification)'),
          h('button', { onclick: () => rpc('sys.battery') }, 'Allow in background'),
          h('button', { onclick: () => rpc('sys.notifications') }, 'Notification settings'))),

      ...bar('Keys (.env)',
        h('div', { class: 'sub' }, env.names.length ? 'Stored: ' + env.names.join(', ') : 'No .env stored. Paste KEY=value lines (see AI Writer tab), save, then press "Reload .env" there.'),
        h('textarea', { id: 'nqpEnv', placeholder: 'GROQ_API_KEY=...\nX_ACCESS_TOKEN=...', autocomplete: 'off', spellcheck: 'false' }),
        h('div', { class: 'row' },
          h('button', { class: 'primary', onclick: async () => { await rpc('env.write', { text: $('#nqpEnv').value }); await rpc('msg.send', { message: JSON.stringify({ type: 'reloadEnv' }) }); toast('Keys saved'); render(); } }, 'Save keys'),
          env.names.length ? h('button', { class: 'danger', onclick: async () => { await rpc('env.write', { text: '' }); await rpc('msg.send', { message: JSON.stringify({ type: 'reloadEnv' }) }); toast('Keys removed'); render(); } }, 'Remove stored keys') : '')),
    );
  }

  async function act(what) {
    state.busy = what; render();
    try {
      if (what === 'check') state.upd = await rpc('update.check');
      else if (what === 'web') { const r = await rpc('update.applyWeb'); toast('Code updated to v' + r.version); state.upd = null; return; }   // the page reloads itself
      else if (what === 'apk') { await rpc('update.installApk'); toast('Follow the system prompt to install'); }
    } catch (e) { state.upd = { error: e.message }; }
    state.busy = ''; render();
  }

  nqp.on('x.login', () => { toast('X login finished'); if (dlg.classList.contains('open')) render(); });
  nqp.on('update.available', u => { state.upd = u; btn.classList.toggle('upd', !!(u.web || u.apk)); });

  function mount() {
    const hdr = $('header') || document.body;
    hdr.append(btn);
    document.body.append(dlg, toastEl);
    btn.onclick = () => { dlg.classList.add('open'); render(); };
    rpc('update.state').then(u => { if (u) { state.upd = u; btn.classList.toggle('upd', !!(u.web || u.apk)); } }).catch(() => {});
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', mount); else mount();
  // the stylesheet is linked by the native injector; the link is added here too when opened by a test page
  if (!$('link[href$="/shell/android.css"]')) document.head.append(h('link', { rel: 'stylesheet', href: '/shell/android.css' }));
})();
