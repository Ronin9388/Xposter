# Porting map: Chrome extension → Android

Source analysed: Queue Poster v1.35.0 (MV3 extension: `background.js` service worker, `dashboard.html/js/css`, `panel.*`,
`sidebar.js`/`preview.js` content scripts, `lib.js`, `presets.js`, `skins.js`, plus the optional Python "keeper").

## Chrome API → Android replacement

| Extension uses | On Android | Where |
|---|---|---|
| `chrome.storage.local` (+`onChanged`) | One file per key, in-memory cache, change events pushed to both pages | `Store.kt`, shim |
| `chrome.runtime.sendMessage/onMessage` (UI ⇄ worker) | Routed through the hub to the engine page and back | shim `msg.*`, `Hub.kt` |
| `chrome.runtime.getURL`, `getManifest` | `https://appassets.androidplatform.net/www/…`; `.env` and `prompts.json` map to `/user/` (not replaced by updates) | shim, `WebHost.kt` |
| `fetch` to any site (host permissions bypass CORS) | Cross-site `fetch` replaced by native HTTP (FormData/Blob bodies serialised by the browser) | shim, `Http.kt` |
| `chrome.alarms` | Timers inside the engine page + native 30 s ping so throttled timers catch up | shim, `EngineService.kt` |
| Service worker lifetime | Foreground service owning a hidden WebView; restarts after boot | `EngineService.kt`, `BootReceiver` |
| `chrome.tabs.create/update/remove/query/onUpdated` | Hidden desktop-UA WebViews, shared cookies | `Tabs.kt` |
| `chrome.scripting.executeScript({func,args})` | `evaluateJavascript` of the function's source; result returned via `NQPTab.done` | shim, `Tabs.kt` |
| `chrome.notifications` | Android notifications | `Hub.notify` |
| `chrome.contextMenus`, `sidePanel`, `windows` | No-ops (no equivalent / not needed) | shim |
| `importScripts('presets.js','lib.js','skins.js')` | Same files loaded in the same order by `<script>` tags; `importScripts` is a no-op | `shell/engine.html` |
| Blob downloads (`<a download>`) | Saved to Downloads/QueuePoster | `android-ui.js`, `Hub.saveToDownloads` |
| `alert/confirm/prompt`, file chooser | Native dialogs / system picker | `MainActivity.kt` |
| Native messaging to the keeper (`sendNativeMessage`) | `savePrompts` writes `prompts.json` in app storage; other commands report "not available" | shim |

## Feature by feature

| Feature | Android |
|---|---|
| Queue, Write, Links, Feeds, Blocks, AI, Publishing, Security, Logs, Looks tabs and skins | **Same code**, same look (dashboard runs full-screen; its layout is already responsive) |
| Add by link / Pull from sites / RSS & sitemap feeds | Same code, via native HTTP |
| AI writer (Groq, OpenAI, Ollama… per `.env`) | Same code; keys via App → Keys |
| Publish: X API, Webhook | Same code, works with no login |
| Publish: Browser | Same page automation in a hidden WebView; needs one-time X login (App → Log in to X) |
| Auto-post schedule, windows, spacing, pauses, failure notices | Same code; runs in the foreground service |
| Export / import settings & lists | Same code; exports land in Downloads/QueuePoster |
| Popup (`panel.html`), side panel, x.com sidebar content scripts | Not used: the dashboard replaces them |
| Keeper (Python, keeps Chrome alive, saves prompts file) | Not needed: the app *is* the keeper. Its options are hidden |
| "Use my open X tab", hidden window, stall watchdog | Hidden (no desktop Chrome); the hidden WebView replaces them |
| Right-click "Looks" menu | Looks tab |

## Native call contract (shim ⇄ `Hub.kt`; `tools/test-e2e.mjs` mocks exactly this)

`NQPNative.call(id, method, argsJson)` → answer via `__nqp.reply(id, ok, json)`. Events native→page: `storage`, `msg`, `tab`, `tick`, `x.login`, `update.available`.

`storage.get|set|remove|clear` · `http`, `http.cancel` · `msg.send`, `msg.reply` · `tabs.create|update|remove|reload|get|list|exec` ·
`notify` · `engine.ready`, `engine.wake` · `file.write`, `file.save` · `env.read|write` · `app.info`, `app.setAutoCheck`, `app.setKeepAlive` ·
`update.state|check|applyWeb|installApk` · `x.status|login|logout` · `sys.battery`, `sys.notifications`

## When the extension changes

* New version, same file layout: `node tools/sync-web.mjs <folder>` then `make-release.mjs` (code update, no reinstall).
* It starts using a Chrome API not listed above: the test (`tools/test-e2e.mjs`) or the dashboard console will throw
  `chrome.<x> is undefined`. Add it to `shell/android-shim.js` (JS) and, if it needs the phone, a method in `Hub.kt`; that needs an app update (`apk`).
* It adds a desktop-only option to the dashboard: hide it in `shell/android.css`.
