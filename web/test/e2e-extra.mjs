// Extra browser checks: EXIF-rotated photos, zoom-to-match, live mode with a fake camera, offline reload via the service worker.
//   PLAYWRIGHT_PATH=... node test/e2e-extra.mjs /tmp/nf-fix      (needs test/make_fixtures.py output + exif/live files, see below)
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';
import { execFileSync } from 'node:child_process';

const here = path.dirname(fileURLToPath(import.meta.url));
const require = createRequire(import.meta.url);
const { chromium } = require(process.env.PLAYWRIGHT_PATH || 'playwright');
const fixDir = process.argv[2] || '/tmp/nf-fix';
const outDir = path.join(here, '..', 'test-output');
fs.mkdirSync(outDir, { recursive: true });
const expected = JSON.parse(fs.readFileSync(path.join(fixDir, 'expected.json'), 'utf8')).find((f) => f.name === 'shelf_mid.jpg');

// EXIF-orientation copies of shelf_mid.jpg and a fake-camera clip (needs PIL + ffmpeg)
execFileSync('python3', ['-c', `
from PIL import Image
im = Image.open('${fixDir}/shelf_mid.jpg')
for orient, rot in ((6, 90), (3, 180), (8, -90)):
    ex = Image.Exif(); ex[0x0112] = orient
    im.rotate(rot, expand=True).save('${fixDir}/shelf_mid_exif%d.jpg' % orient, quality=90, exif=ex)
big = Image.open('${fixDir}/shelf_big.jpg').crop((0, 0, 1920, 1080)).resize((1280, 720))
big.save('${fixDir}/live.jpg')
`]);
execFileSync('ffmpeg', ['-y', '-loglevel', 'error', '-loop', '1', '-i', `${fixDir}/live.jpg`, '-t', '6', '-r', '5', '-pix_fmt', 'yuv420p', `${fixDir}/live.y4m`]);

const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.png': 'image/png', '.webmanifest': 'application/manifest+json', '.gz': 'application/gzip' };
const root = path.join(here, '..', 'public');
const server = http.createServer((req, res) => {
  let p = decodeURIComponent(new URL(req.url, 'http://x').pathname);
  if (p === '/index.html') { res.writeHead(307, { location: '/' }); res.end(); return; } // like Workers static assets
  if (p.endsWith('/')) p += 'index.html';
  const f = path.join(root, p);
  if (!f.startsWith(root) || !fs.existsSync(f)) { res.writeHead(404); res.end('nf'); return; }
  res.writeHead(200, { 'content-type': MIME[path.extname(f)] || 'application/octet-stream' });
  fs.createReadStream(f).pipe(res);
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const base = process.env.BASE_URL || `http://127.0.0.1:${server.address().port}/`;

let failures = 0;
const check = (ok, msg) => { console.log(ok ? '  PASS' : '  FAIL', msg); if (!ok) failures++; };
const center = (b) => ({ x: (b.tl.x + b.tr.x) / 2, y: (b.tl.y + b.bl.y) / 2 });
const inRect = (p, [x, y, w, h]) => p.x >= x && p.x <= x + w && p.y >= y && p.y <= y + h;

const browser = await chromium.launch({
  args: ['--use-fake-device-for-media-stream', '--use-fake-ui-for-media-stream', `--use-file-for-fake-video-capture=${fixDir}/live.y4m`],
});
const ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 3, isMobile: true, hasTouch: true, permissions: ['camera'] });
const page = await ctx.newPage();
page.on('pageerror', (e) => console.log('  [pageerror]', e.message));
await page.goto(base);
await page.waitForFunction(() => window.__nf);
await page.fill('#query', '6463');

// ---- EXIF orientation: boxes must land on the labels as the photo is *displayed* (portrait files are the norm on phones)
for (const o of [6, 3, 8]) {
  console.log(`\n== EXIF orientation ${o}`);
  await page.setInputFiles('#fileGallery', path.join(fixDir, `shelf_mid_exif${o}.jpg`));
  await page.waitForFunction(() => window.__nf.session && !window.__nf.scanning && document.getElementById('busy').hidden, null, { timeout: 300000 });
  const d = await page.evaluate(() => ({ w: window.__nf.photo.width, h: window.__nf.photo.height, m: window.__nf.matches.map((m) => m.box) }));
  // The file stores rotated pixels; the displayed picture is the original upright one
  const want = expected.labels.filter((l) => l.number === '6463');
  let ok = 0;
  for (const b of d.m) { const c = center(b); if (want.some((l) => inRect(c, l.rect))) ok++; }
  check(d.w === expected.w && d.h === expected.h, `orientation ${o}: decoded upright ${d.w}x${d.h}`);
  check(ok === want.length && d.m.length === want.length, `orientation ${o}: ${ok}/${want.length} labels boxed upright (${d.m.length} boxes)`);
}

// ---- zoom to a match and screenshot
await page.setInputFiles('#fileGallery', path.join(fixDir, 'shelf_mid.jpg'));
await page.waitForFunction(() => window.__nf.session && !window.__nf.scanning && document.getElementById('busy').hidden, null, { timeout: 300000 });
await page.screenshot({ path: path.join(outDir, 'ui-fit.png') });
await page.click('#next');
await page.waitForTimeout(500);
await page.screenshot({ path: path.join(outDir, 'ui-zoomed.png') });
const zoom = await page.evaluate(() => getComputedStyle(document.querySelector('.vstage')).transform);
check(zoom !== 'none' && !zoom.startsWith('matrix(1, 0, 0, 1,'), `next-match zooms the view (${zoom.slice(0, 40)}...)`);

// ---- offline: service worker caches the app + OCR engine, reload works with the network cut
await page.waitForFunction(async () => (await navigator.serviceWorker.getRegistration())?.active, null, { timeout: 30000 });
await page.waitForTimeout(3000);
const cached = await page.evaluate(async () => { const ks = await caches.keys(); let n = 0; for (const k of ks) n += (await (await caches.open(k)).keys()).length; return { ks, n }; });
check(cached.n >= 20, `service worker cached ${cached.n} files in ${cached.ks.length} caches`);
await page.reload();
await page.waitForFunction(() => navigator.serviceWorker.controller);
await ctx.setOffline(true);
await page.reload();
await page.fill('#query', '6463');
await page.setInputFiles('#fileGallery', path.join(fixDir, 'shelf_big.jpg'));
await page.waitForFunction(() => window.__nf.session && !window.__nf.scanning && document.getElementById('busy').hidden, null, { timeout: 300000 });
const off = await page.evaluate(() => window.__nf.matches.length);
check(off === 3, `OFFLINE: page reloaded and scanned a photo, found ${off}/3`);
await ctx.setOffline(false);

// ---- live mode with a fake camera showing big labels
console.log('\n== live mode (fake camera)');
await page.reload();
await page.waitForFunction(() => window.__nf);
await page.fill('#query', '6463');
await page.click('#liveBtn');
await page.waitForFunction(() => window.__nf.liveOn, null, { timeout: 60000 });
await page.waitForFunction(() => document.querySelectorAll('#liveSvg rect.hit').length > 0, null, { timeout: 120000 }).catch(() => {});
const boxes = await page.evaluate(() => document.querySelectorAll('#liveSvg rect.hit').length);
const note = await page.textContent('#note');
await page.screenshot({ path: path.join(outDir, 'ui-live.png') });
check(boxes > 0, `live mode drew ${boxes} red box(es); ${note}`);
await page.click('#liveBtn');

await browser.close();
server.close();
console.log(failures ? `\n${failures} FAILED` : '\nall passed');
process.exit(failures ? 1 : 0);
