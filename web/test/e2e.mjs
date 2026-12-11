// End-to-end OCR test in headless Chromium (Playwright): uploads synthetic shelf photos with blue labels
// ("FiFo-Nr. 6463" ...) at several sizes and checks which labels get a red box.
//
//   cd web && npm i --no-save playwright && npx playwright install chromium
//   python3 test/make_fixtures.py /tmp/nf-fix && node test/e2e.mjs /tmp/nf-fix
//
// Env: BASE_URL=https://... tests a deployed site instead of the local static server.
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';

const here = path.dirname(fileURLToPath(import.meta.url));
const require = createRequire(import.meta.url);
const { chromium } = require(process.env.PLAYWRIGHT_PATH || 'playwright');
const fixDir = process.argv[2] || '/tmp/nf-fix';
const outDir = path.join(here, '..', 'test-output');
fs.mkdirSync(outDir, { recursive: true });
const expected = JSON.parse(fs.readFileSync(path.join(fixDir, 'expected.json'), 'utf8'));

const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.png': 'image/png', '.webmanifest': 'application/manifest+json', '.gz': 'application/gzip', '.json': 'application/json' };
function serve() {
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
  return new Promise((r) => server.listen(0, '127.0.0.1', () => r({ server, url: `http://127.0.0.1:${server.address().port}/` })));
}

const center = (b) => ({ x: (b.tl.x + b.tr.x) / 2, y: (b.tl.y + b.bl.y) / 2 });
const inRect = (p, [x, y, w, h]) => p.x >= x && p.x <= x + w && p.y >= y && p.y <= y + h;

let failures = 0;
const check = (ok, msg) => { console.log(ok ? '  PASS' : '  FAIL', msg); if (!ok) failures++; };

const local = process.env.BASE_URL ? null : await serve();
const base = process.env.BASE_URL || local.url;
const browser = await chromium.launch();
const ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 3, isMobile: true, hasTouch: true });
const page = await ctx.newPage();
page.on('console', (m) => { if (m.type() === 'error' || m.type() === 'warning') console.log('  [browser]', m.text().slice(0, 200)); });
page.on('pageerror', (e) => console.log('  [pageerror]', e.message));
await page.goto(base + (process.env.WORKERS ? '?workers=' + process.env.WORKERS : ''));
await page.waitForFunction(() => window.__nf);

const sizes = (process.env.ONLY ? process.env.ONLY.split(',') : null);
const results = [];
for (const fx of expected) {
  if (sizes && !sizes.some((s) => fx.name.includes(s))) continue;
  console.log(`\n== ${fx.name} (${fx.w}x${fx.h}, ${fx.labels.length} labels)`);
  for (const query of ['6463', '64635']) {
    await page.fill('#query', query);
    const t0 = Date.now();
    await page.setInputFiles('#fileGallery', path.join(fixDir, fx.name));
    await page.waitForFunction(() => window.__nf.session && !window.__nf.scanning && document.getElementById('busy').hidden, null, { timeout: 600000 });
    // let a possible auto-continue (deeper stages) start and finish
    await page.waitForTimeout(1200);
    await page.waitForFunction(() => !window.__nf.scanning, null, { timeout: 600000 });
    const ms = Date.now() - t0;
    const data = await page.evaluate(() => ({
      matches: window.__nf.matches.map((m) => ({ box: m.box, fuzzy: m.fuzzy })),
      stageMs: window.__nf.session.stageMs, tiles: window.__nf.session.results.length, failed: window.__nf.session.failedTiles,
    }));
    const want = fx.labels.filter((l) => l.number === query);
    const wrong = fx.labels.filter((l) => l.number !== query);
    let found = 0, falsePos = 0, stray = 0;
    for (const m of data.matches) {
      const c = center(m.box);
      if (want.some((l) => inRect(c, l.rect))) found++;
      else if (wrong.some((l) => inRect(c, l.rect))) falsePos++;
      else stray++;
    }
    console.log(`  query ${query}: ${found}/${want.length} labels boxed, ${falsePos} false positives, ${stray} stray; total ${ms} ms, tiles ${data.tiles}, stages ${JSON.stringify(data.stageMs)}`);
    results.push({ fixture: fx.name, query, want: want.length, found, falsePos, stray, ms, stageMs: data.stageMs });
    if (found < want.length) console.log('  missing:', JSON.stringify(want.filter((l) => !data.matches.some((m) => inRect(center(m.box), l.rect))).map((l) => l.rect)));
    check(falsePos === 0 && stray === 0, `${fx.name} ${query}: no near-miss labels boxed`);
    // the 'nano' picture (8 px digits, 500+ labels) is a stress test: >=95% is required, everything else must be perfect
    const need = fx.name.includes('nano') ? Math.ceil(want.length * 0.95) : want.length;
    check(found >= need, `${fx.name} ${query}: ${need === want.length ? 'all' : '>=95% of'} ${want.length} matching labels boxed (got ${found})`);
    if (process.env.DEEP) {
      // press SEARCH DEEPER: runs the 2x upscaled small-tile pass over the same photo
      const d0 = Date.now();
      await page.click('#deeper');
      await page.waitForFunction(() => !window.__nf.scanning && document.getElementById('busy').hidden, null, { timeout: 900000 });
      const dms = Date.now() - d0;
      const d2 = await page.evaluate(() => ({ matches: window.__nf.matches.map((m) => m.box), stageMs: window.__nf.session.stageMs }));
      let f2 = 0, fp2 = 0;
      for (const b of d2.matches) { const c = center(b); if (want.some((l) => inRect(c, l.rect))) f2++; else { fp2++; const l = fx.labels.find((l) => inRect(c, l.rect)); console.log('   extra box at', Math.round(c.x), Math.round(c.y), 'on label', l ? `${l.number} ${l.rect}` : 'none'); } }
      console.log(`  after SEARCH DEEPER: ${f2}/${want.length} boxed, ${fp2} false/stray; deep pass ${dms} ms`);
      check(fp2 === 0 && f2 >= found, `${fx.name} ${query}: deeper pass keeps results and adds no false positives`);
      results.at(-1).deeper = { found: f2, falsePos: fp2, ms: dms };
    }
    if (query === '6463') await page.screenshot({ path: path.join(outDir, `${fx.name.replace('.jpg', '')}.png`) });
  }
}
fs.writeFileSync(path.join(outDir, 'results.json'), JSON.stringify(results, null, 1));
await browser.close();
local?.server.close();
console.log(failures ? `\n${failures} FAILED` : '\nall passed');
process.exit(failures ? 1 : 0);
