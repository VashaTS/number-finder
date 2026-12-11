// Port of TilingTest.kt and MatchSmootherTest.kt
import test from 'node:test';
import assert from 'node:assert/strict';
import { TileGrid, ScanMerger, irect, sampleFor, StagePlan, Stage, MatchSmoother } from '../public/js/tiling.js';
import { quadOfRect, minX, maxX, minY, CoverTransform } from '../public/js/geometry.js';

test('axis: single tile when small', () => {
  assert.deepEqual(TileGrid.axis(1000, 1280, 256), [[0, 1000]]);
  assert.deepEqual(TileGrid.axis(1280, 1280, 256), [[0, 1280]]);
});

test('axis covers and overlaps', () => {
  for (const total of [1281, 2000, 3000, 4000, 4608, 6000, 9000]) {
    const a = TileGrid.axis(total, 1280, 256);
    assert.equal(a[0][0], 0);
    assert.equal(a.at(-1)[0] + a.at(-1)[1], total);
    for (let i = 1; i < a.length; i++) {
      const overlap = a[i - 1][0] + a[i - 1][1] - a[i][0];
      assert.ok(overlap >= 256, `total=${total} overlap=${overlap}`);
      assert.ok(a[i][0] > a[i - 1][0]);
    }
    assert.ok(a.every((t) => t[1] === 1280));
  }
});

test('grid for 12 MP photo', () => {
  const t = TileGrid.tiles(4000, 3000, 1280, 256);
  assert.equal(t.length, 12);
  assert.ok(t.every((r) => r.x >= 0 && r.y >= 0 && r.right <= 4000 && r.bottom <= 3000));
  for (const x of [0, 1279, 1280, 2000, 3999]) for (const y of [0, 1279, 1500, 2999])
    assert.ok(t.some((r) => x >= r.x && x < r.right && y >= r.y && y < r.bottom), `(${x},${y})`);
});

test('small image is one tile', () => assert.deepEqual(TileGrid.tiles(800, 600, 1280, 256), [irect(0, 0, 800, 600)]));

test('sample bounds tile count', () => {
  assert.equal(sampleFor(4000, 4608), 1);
  assert.equal(sampleFor(8000, 4608), 2);
  assert.equal(sampleFor(16000, 4608), 4);
  const s = sampleFor(8000, 4608);
  assert.equal(TileGrid.tiles(8000, 6000, 1280 * s, 256 * s).length, 12);
});

test('stage plan: 12 MP = coarse+deep, 50 MP = coarse(sample 2)+full, no deep', () => {
  const a = StagePlan.stages(4032, 3024).map((s) => s.stage);
  assert.deepEqual(a, [Stage.COARSE, Stage.DEEP]);
  const b = StagePlan.stages(8000, 6000).map((s) => s.stage);
  assert.deepEqual(b, [Stage.COARSE, Stage.FULL]);
  assert.deepEqual(StagePlan.fresh(4032, 3024).map((s) => s.stage), [Stage.COARSE]);
});

// ---- merge ----
const line = (text, x, y, w = 10) => ({
  chars: [...text].map((c, i) => ({ ch: c, box: quadOfRect(x + i * w, y, x + (i + 1) * w, y + 20) })),
});

test('transformLines scales and offsets', () => {
  const out = ScanMerger.transformLines([line('64', 10, 5)], 2, 2, 1000, 500);
  assert.equal(minX(out[0].chars[0].box), 1020);
  assert.equal(minY(out[0].chars[0].box), 510);
  assert.equal(maxX(out[0].chars[1].box), 1060);
});

test('match in overlap is reported once', () => {
  const t1 = irect(0, 0, 1280, 1280), t2 = irect(1024, 0, 1280, 1280);
  const r = [{ tile: t1, lines: [line('6461', 1100, 300)] }, { tile: t2, lines: [line('6461', 1100.5, 300.5)] }];
  const m = ScanMerger.merge(r, '6461', 2304, 1280);
  assert.equal(m.matches.length, 1);
  assert.equal(m.lines.length, 1);
});

test('two real labels stay two', () => {
  const r = [{ tile: irect(0, 0, 1280, 1280), lines: [line('6463', 100, 100), line('6463', 600, 900)] }];
  assert.equal(ScanMerger.merge(r, '6463', 1280, 1280).matches.length, 2);
});

test('match cut by interior edge is dropped', () => {
  const cut = { tile: irect(0, 0, 1280, 1280), lines: [line('6491', 1240, 100)] };
  assert.equal(ScanMerger.merge([cut], '6491', 2304, 1280).matches.length, 0);
  assert.equal(ScanMerger.merge([cut], '6491', 1280, 1280).matches.length, 1); // image border: fine
  const whole = { tile: irect(1024, 0, 1280, 1280), lines: [line('64915', 1240, 100)] };
  assert.equal(ScanMerger.merge([cut, whole], '6491', 2304, 1280).matches.length, 0);
});

test('match within one text height of an interior tile edge is dropped (cut-off leading digit)', () => {
  // "26463" cut by a tile starting at x=1024: only "6463" is visible, 12 px from the edge, glyphs 20 px tall
  const cut = { tile: irect(1024, 0, 1280, 1280), lines: [line('6463', 1036, 100)] };
  assert.equal(ScanMerger.merge([cut], '6463', 4000, 1280).matches.length, 0);
  const fine = { tile: irect(1024, 0, 1280, 1280), lines: [line('6463', 1080, 100)] };
  assert.equal(ScanMerger.merge([fine], '6463', 4000, 1280).matches.length, 1);
  // at the border of the photo itself nothing is cut
  const border = { tile: irect(0, 0, 1280, 1280), lines: [line('6463', 4, 100)] };
  assert.equal(ScanMerger.merge([border], '6463', 4000, 1280).matches.length, 1);
});

test('exact reading beats fuzzy duplicate', () => {
  const t = irect(0, 0, 1280, 1280);
  const m = ScanMerger.merge([{ tile: t, lines: [line('646l', 100, 100)] }, { tile: t, lines: [line('6461', 100, 100)] }], '6461', 1280, 1280).matches;
  assert.equal(m.length, 1);
  assert.equal(m[0].fuzzy, false);
});

test('overview and tile agree on big text', () => {
  const overview = { tile: irect(0, 0, 4000, 3000), lines: [line('6461', 1500, 1200, 80)] };
  const tile = { tile: irect(1024, 1024, 1280, 1280), lines: [line('646', 1500, 1200, 80)] };
  assert.equal(ScanMerger.merge([overview, tile], '6461', 4000, 3000).matches.length, 1);
});

test('overlapRatio', () => {
  const a = quadOfRect(0, 0, 10, 10);
  assert.ok(Math.abs(ScanMerger.overlapRatio(a, a) - 1) < 1e-6);
  assert.equal(ScanMerger.overlapRatio(a, quadOfRect(20, 20, 30, 30)), 0);
  assert.ok(Math.abs(ScanMerger.overlapRatio(a, quadOfRect(5, 0, 15, 10)) - 0.5) < 1e-6);
});

test('cover transform centres and crops', () => {
  const t = new CoverTransform(1000, 500, 300, 300); // scale 0.6, offsetX -150
  assert.ok(Math.abs(t.scale - 0.6) < 1e-9);
  assert.ok(Math.abs(t.map({ x: 500, y: 250 }).x - 150) < 1e-9);
});

test('match smoother holds then drops', () => {
  const m = { box: quadOfRect(0, 0, 1, 1), fuzzy: false };
  const s = new MatchSmoother(800);
  assert.deepEqual(s.update(1000, [m]), [m]);
  assert.deepEqual(s.update(1500, []), [m]);
  assert.deepEqual(s.update(1800, []), [m]);
  assert.deepEqual(s.update(1801, []), []);
  assert.deepEqual(s.update(1900, []), []);
  s.update(2000, [m]); s.reset();
  assert.deepEqual(s.update(2010, []), []);
});
