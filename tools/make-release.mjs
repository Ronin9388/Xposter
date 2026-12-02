// Builds the files you publish for updates.
//
//   node tools/make-release.mjs --init-keys
//       One time. Creates release-keys/update-private.pem and prints the public key for gradle.properties (QP_UPDATE_PUBKEY).
//       KEEP the private key safe and secret: whoever has it can push code into every installed app.
//
//   node tools/make-release.mjs --web <extension folder> [--notes "what changed"] [--min-shell 1]
//                               [--apk path/to/app-release.apk --apk-code 2 --apk-name 1.36.0] [--out dist]
//       Creates dist/web-<version>.zip, dist/latest.json and dist/latest.json.sig. Upload all of dist/ to the
//       address you set as QP_UPDATE_URL. URLs inside latest.json are relative to latest.json, so the folder can live anywhere.
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.join(here, '..');
const args = process.argv.slice(2);
const opt = n => { const i = args.indexOf('--' + n); return i < 0 ? undefined : args[i + 1]; };
const KEY = path.join(root, 'release-keys', 'update-private.pem');

if (args.includes('--init-keys')) {
  if (fs.existsSync(KEY)) { console.error('A key already exists at ' + KEY + ' - not overwriting it.'); process.exit(1); }
  const { privateKey, publicKey } = crypto.generateKeyPairSync('ec', { namedCurve: 'P-256' });
  fs.mkdirSync(path.dirname(KEY), { recursive: true });
  fs.writeFileSync(KEY, privateKey.export({ type: 'pkcs8', format: 'pem' }), { mode: 0o600 });
  console.log('Private key written to ' + KEY + '  (back it up; never publish it)\n');
  console.log('Put this line in gradle.properties:\nQP_UPDATE_PUBKEY=' + publicKey.export({ type: 'spki', format: 'der' }).toString('base64'));
  process.exit(0);
}

const ext = path.resolve(opt('web') || '');
if (!fs.existsSync(path.join(ext, 'manifest.json'))) { console.error('usage: see the header of tools/make-release.mjs'); process.exit(2); }
if (!fs.existsSync(KEY)) { console.error('No signing key yet. Run: node tools/make-release.mjs --init-keys'); process.exit(2); }
const out = path.resolve(opt('out') || path.join(root, 'dist'));
fs.mkdirSync(out, { recursive: true });

// ---- minimal zip writer (stored sizes in the local headers, which is what Android's ZipInputStream needs) ----
const crc32 = zlib.crc32 || (b => { let c, crc = ~0; for (const x of b) { c = (crc ^ x) & 0xff; for (let k = 0; k < 8; k++) c = c & 1 ? (c >>> 1) ^ 0xedb88320 : c >>> 1; crc = (crc >>> 8) ^ c; } return ~crc >>> 0; });
const files = [];
const walk = (d, rel = '') => { for (const e of fs.readdirSync(d, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name))) {
  if (['.env', 'prompts.json', 'node_modules'].includes(e.name) || e.name.startsWith('.git')) continue;
  const r = rel ? rel + '/' + e.name : e.name;
  e.isDirectory() ? walk(path.join(d, e.name), r) : files.push([r, fs.readFileSync(path.join(d, e.name))]);
} };
walk(ext);
const locals = [], central = [];
let offset = 0;
for (const [name, data] of files) {
  const n = Buffer.from(name), comp = zlib.deflateRawSync(data, { level: 9 }), crc = crc32(data);
  const lh = Buffer.alloc(30); lh.writeUInt32LE(0x04034b50, 0); lh.writeUInt16LE(20, 4); lh.writeUInt16LE(0x0800, 6); lh.writeUInt16LE(8, 8);
  lh.writeUInt16LE(0, 10); lh.writeUInt16LE(0x21, 12); lh.writeUInt32LE(crc, 14); lh.writeUInt32LE(comp.length, 18); lh.writeUInt32LE(data.length, 22); lh.writeUInt16LE(n.length, 26);
  locals.push(lh, n, comp);
  const ch = Buffer.alloc(46); ch.writeUInt32LE(0x02014b50, 0); ch.writeUInt16LE(20, 4); ch.writeUInt16LE(20, 6); ch.writeUInt16LE(0x0800, 8); ch.writeUInt16LE(8, 10);
  ch.writeUInt16LE(0, 12); ch.writeUInt16LE(0x21, 14); ch.writeUInt32LE(crc, 16); ch.writeUInt32LE(comp.length, 20); ch.writeUInt32LE(data.length, 24); ch.writeUInt16LE(n.length, 28); ch.writeUInt32LE(offset, 42);
  central.push(ch, n);
  offset += 30 + n.length + comp.length;
}
const cd = Buffer.concat(central), end = Buffer.alloc(22);
end.writeUInt32LE(0x06054b50, 0); end.writeUInt16LE(files.length, 8); end.writeUInt16LE(files.length, 10); end.writeUInt32LE(cd.length, 12); end.writeUInt32LE(offset, 16);

const ver = JSON.parse(fs.readFileSync(path.join(ext, 'manifest.json'), 'utf8')).version;
const zipName = `web-${ver}.zip`;
const zip = Buffer.concat([...locals, cd, end]);
fs.writeFileSync(path.join(out, zipName), zip);
const sha = b => crypto.createHash('sha256').update(b).digest('hex');

const manifest = { schema: 1, web: { version: ver, url: zipName, sha256: sha(zip), minShell: Number(opt('min-shell') || 1), notes: opt('notes') || '' } };
if (opt('apk')) {
  const apk = fs.readFileSync(path.resolve(opt('apk'))), apkName = `queue-poster-${opt('apk-name')}.apk`;
  if (!opt('apk-code') || !opt('apk-name')) { console.error('--apk needs --apk-code and --apk-name'); process.exit(2); }
  fs.writeFileSync(path.join(out, apkName), apk);
  manifest.apk = { versionCode: Number(opt('apk-code')), versionName: opt('apk-name'), url: apkName, sha256: sha(apk), notes: opt('notes') || '' };
}
const body = Buffer.from(JSON.stringify(manifest, null, 2));
fs.writeFileSync(path.join(out, 'latest.json'), body);
const sig = crypto.sign('sha256', body, { key: crypto.createPrivateKey(fs.readFileSync(KEY)), dsaEncoding: 'der' });
fs.writeFileSync(path.join(out, 'latest.json.sig'), sig.toString('base64'));
console.log(`Wrote ${out}\n  ${zipName} (${(zip.length / 1024).toFixed(0)} KB, ${files.length} files)\n  latest.json + latest.json.sig${manifest.apk ? '\n  ' + manifest.apk.url : ''}`);
