# Queue Poster for Android

An Android app built from the Queue Poster Chrome extension's **own code**. The dashboard you know (same HTML, CSS, JS, skins,
tabs, settings) is the app's screen, and the extension's `background.js` is its engine. Nothing in the extension's files is
edited: a small compatibility layer (`shell/`) gives them the `chrome.*` features Chrome used to provide.

```
 phone                                                                   what runs
 ┌───────────────────────────┐   ┌─────────────────────────────────────┐
 │ MainActivity (screen)     │   │ EngineService (foreground service)  │
 │  WebView: dashboard.html  │◀─▶│  hidden WebView: engine.html        │   original dashboard.js / panel code
 │  + android-shim.js        │   │  = background.js + lib.js ...       │   original background.js
 │  + android-ui.js (App btn)│   │  + android-shim.js                  │
 └────────────┬──────────────┘   └───────────────┬─────────────────────┘
              └──────────── Hub.kt (one generic async call) ───────────┘
                 Store (storage) · Http (fetch without CORS) · Tabs (hidden WebViews + executeScript)
                 Updater · notifications · file save · X login
```

## Status: read this first

| | |
|---|---|
| JavaScript layer (shim, engine page, Android overlay) | **Tested** in real Chromium (`node tools/test-e2e.mjs`, 26 checks): original `background.js` + dashboard boot, queue/add/ingest with photo, webhook and X API publishing (multipart upload), virtual tabs + `executeScript` with the real `collectDom`, alarms, storage events, exports. |
| Update crypto + zip format | **Tested** against Java: Node-signed manifest verifies with `SHA256withECDSA`, tampering is rejected, `ZipInputStream` reads the bundle. |
| Kotlin / Gradle project | **Written but not compiled**: this workspace has no Android SDK. Expect to fix a few compile errors on the first build in Android Studio; they will be small and local. |
| On a real phone | **Not yet run.** Three things must be checked on a device (see "Known risks"). |

## Build

1. Install **Android Studio** (it brings the SDK and JDK 17). Open this folder.
2. Put the extension's folder next to this one and sync it in (repeat for every new extension version):
   `node tools/sync-web.mjs ../queue-poster` (needs Node 18+)
3. Run on a phone (USB debugging) or **Build > Build APK**.

For a release APK create `keystore.properties` next to `settings.gradle.kts`:
```
storeFile=my-release.jks
storePassword=...
keyAlias=...
keyPassword=...
```
**Keep that keystore forever and back it up.** Android only installs an update if it is signed with the same key.

## First run on the phone

* Allow notifications.
* Tap **App** (top right) → **Allow in background** so Android does not stop the engine. Turn "Keep running" on.
* **Keys:** paste your `.env` lines (`GROQ_API_KEY=…`, X API tokens…) into App → Keys, Save, then press *Reload .env* in the AI Writer tab.
* **Publishing method:** X API and Webhook work with no login. For **Browser** publishing, App → *Log in to X* once (use username + password; "Sign in with Google" is refused in app browsers).

## Updates

Two kinds, announced by one signed file you host over HTTPS (any static host, GitHub Pages / Releases, your server):

| | what changes | how it reaches the phone |
|---|---|---|
| **Code update** ("web") | the extension's files: UI, features, fixes | App → *Update code to vX*. Downloaded, verified, used from the next load. **No reinstall.** Rolled back automatically if the new code does not start. |
| **App update** ("apk") | native Android code (service, bridge, permissions) | App → *Install app vX*. Downloaded, verified, handed to Android's installer which asks the person to confirm. |

The app checks once a day (switchable) and shows a dot on the **App** button plus a notification.

### One-time setup
```
node tools/make-release.mjs --init-keys          # prints QP_UPDATE_PUBKEY; keeps the private key in release-keys/
```
Put in `gradle.properties`:
```
QP_UPDATE_URL=https://your.host/queue-poster/latest.json
QP_UPDATE_PUBKEY=<the printed line>
```
Without a public key the app refuses every update (nothing unsigned is ever installed).

### Publishing a new version
```
node tools/sync-web.mjs ../queue-poster-NEW         # only when you also want it inside new APKs
node tools/make-release.mjs --web ../queue-poster-NEW --notes "What changed"
#   add  --apk app/build/outputs/apk/release/app-release.apk --apk-code 2 --apk-name 1.36.0   for an app update
```
Upload everything in `dist/` next to `latest.json`. Rules: raise `versionCode` for every APK you publish; a code update that needs
new native features sets `--min-shell <versionCode>` so older apps wait for the APK first.

### What protects the phone
`latest.json` must carry a valid ECDSA-P256 signature from your key; every file's SHA-256 must match the signed values; HTTPS only; zip paths are
checked; downloads are size-limited. Never share `release-keys/update-private.pem`: whoever holds it can run code in every installed app.

Distribution note: self-updating from your own server is meant for **sideloaded** installs. Google Play does not allow an app to
install other APKs, and has its own rules for downloaded code; for Play, publish through Play and use only the Play update flow.

## What is different from the Chrome extension

See `docs/PORTING-MAP.md` for the full table. In short: the dashboard is the whole UI (no popup / side panel / x.com sidebar);
desktop-only options (Python keeper, "use my open X tab", hidden-window and stall settings) are hidden; "Browser" publishing uses a
hidden, desktop-sized WebView logged in to X; the keeper's job of saving prompts is done by the app; background work is a foreground service.

## Known risks (verify on a device first)

1. **Browser publishing** drives x.com inside an off-screen WebView with the same page automation the extension uses. A WebView that is not
   on screen may be throttled by Android and x.com may change its page. If it misbehaves, **X API or Webhook publishing is the reliable choice** on a phone.
2. **Staying alive in the background.** Android vendors (Xiaomi, Samsung, Huawei…) kill background apps aggressively. Allow the app in battery settings
   (button in App) and, on those brands, set it to "no restrictions"/"autostart". The engine only holds the CPU awake while auto-post or a source/feed is configured.
3. **Memory/speed of large queues.** The queue (with thumbnails) crosses the JS↔native bridge as text on each read. Normal queues are fine; thousands of items will be slow.

## Layout
```
shell/            android-shim.js (chrome.* layer) · engine.html · android-ui.js/.css (App dialog, hides desktop-only options)
app/              Android Studio module (Kotlin) · assets/www = the extension's files (synced) · assets/shell = copy of shell/
tools/            sync-web.mjs · make-release.mjs · test-e2e.mjs
docs/             PORTING-MAP.md
updates-example/  what the hosted update folder looks like
```
After editing anything in `shell/`, run `sync-web.mjs` again (it copies `shell/` into the app).
