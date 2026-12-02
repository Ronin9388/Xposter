// Copies the extension's files (unmodified) and the shell into the Android project's assets.
//
//   node tools/sync-web.mjs <path-to-extension-folder>
//
// Run it every time you get a new version of the extension, then build. The extension's own files are never edited:
// the Android-specific parts live in shell/ and are added at run time.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.join(here, '..');
const ext = path.resolve(process.argv[2] || '');
if (!fs.existsSync(path.join(ext, 'manifest.json')) || !fs.existsSync(path.join(ext, 'background.js'))) {
  console.error('usage: node tools/sync-web.mjs <extension folder containing manifest.json and background.js>');
  process.exit(2);
}
const assets = path.join(root, 'app', 'src', 'main', 'assets');
const SKIP = new Set(['.env', 'prompts.json']);        // the person's own files never ship inside the app

const copy = (from, to, skip = () => false) => {
  fs.mkdirSync(to, { recursive: true });
  for (const e of fs.readdirSync(from, { withFileTypes: true })) {
    if (skip(e.name)) continue;
    const a = path.join(from, e.name), b = path.join(to, e.name);
    e.isDirectory() ? copy(a, b, skip) : fs.copyFileSync(a, b);
  }
};

fs.rmSync(path.join(assets, 'www'), { recursive: true, force: true });
fs.rmSync(path.join(assets, 'shell'), { recursive: true, force: true });
copy(ext, path.join(assets, 'www'), n => SKIP.has(n) || n === 'node_modules' || n.startsWith('.git'));
copy(path.join(root, 'shell'), path.join(assets, 'shell'));

const m = JSON.parse(fs.readFileSync(path.join(ext, 'manifest.json'), 'utf8'));
const need = ['dashboard.html', 'dashboard.js', 'background.js', 'lib.js', 'presets.js', 'skins.js'];
const missing = need.filter(f => !fs.existsSync(path.join(assets, 'www', f)));
if (missing.length) { console.error('The extension folder lacks: ' + missing.join(', ') + ' (did the extension change its file layout? see docs/PORTING-MAP.md)'); process.exit(1); }
console.log(`Synced extension v${m.version} (${fs.readdirSync(path.join(assets, 'www')).length} entries) + shell into app/src/main/assets`);
console.log(`Next: set versionName = "${m.version}" and raise versionCode in app/build.gradle.kts, then build.`);
