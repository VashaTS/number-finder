// Port of DigitMatcherTest.kt - run with: node --test test/
import test from 'node:test';
import assert from 'node:assert/strict';
import { find, maxFuzzy, normalizeQuery } from '../public/js/matcher.js';
import { quadOfRect, quad, pt, minX, maxX, minY } from '../public/js/geometry.js';

/** Every char is w wide, 20 tall, starting at x0,y0. */
const line = (text, x0 = 0, y0 = 0, w = 10) => ({
  chars: [...text].map((c, i) => ({ ch: c, box: quadOfRect(x0 + i * w, y0, x0 + (i + 1) * w, y0 + 20) })),
});
const f = (q, ...texts) => find(texts.map((t) => line(t)), q, true);
const fNoFuzzy = (q, ...texts) => find(texts.map((t) => line(t)), q, false);

test('exact match boxes only the digits', () => {
  const m = f('6461', 'LOC 6461 A');
  assert.equal(m.length, 1);
  assert.equal(minX(m[0].box), 40);
  assert.equal(maxX(m[0].box), 80);
  assert.equal(m[0].fuzzy, false);
});

test('empty or non-digit query finds nothing', () => {
  assert.equal(f('', '6461').length, 0);
  assert.equal(f('abc', '6461').length, 0);
});

test('query keeps only digits', () => assert.equal(normalizeQuery(' 64-61x'), '6461'));

test('whole token only', () => {
  assert.equal(f('6461', '64615').length, 0);
  assert.equal(f('6461', '26461').length, 0);
  assert.equal(f('6461', '64 615').length, 0);
  assert.equal(f('6461', '6461').length, 1);
  assert.equal(f('6461', '6461 5').length, 1); // the 5 is a separate token
  assert.equal(f('6461', '6461-2').length, 1);
  assert.equal(f('6461', 'No.6461').length, 1);
  assert.equal(f('6461', 'A6461B').length, 1);
});

test('the real label: FiFo-Nr. 6463 vs near misses', () => {
  assert.equal(f('6463', 'FiFo-Nr. 6463').length, 1);
  assert.equal(f('6463', 'FiFo-Nr. 64635').length, 0);
  assert.equal(f('6463', 'FiFo-Nr. 26463').length, 0);
  assert.equal(f('6463', 'FiFo-Nr. 6461').length, 0);
  assert.equal(f('6463', 'FiFo-Nr. 6463').length, 1);
});

test('separators inside are ignored', () => {
  for (const t of ['64 61', '64.61', '64-61', '6 4 6 1', '64,61', '64\u00A061']) {
    const m = f('6461', t);
    assert.equal(m.length, 1, t);
    assert.equal(minX(m[0].box), 0);
    assert.equal(maxX(m[0].box), [...t].length * 10);
  }
});

test('other letters break sequences', () => {
  assert.equal(f('6461', '64A61').length, 0);
  assert.equal(f('6461', '64 AB 61').length, 0);
});

test('multiple occurrences across lines', () => {
  const m = find([line('6461'), line('x 6461 6463 6461', 0, 100)], '6461');
  assert.equal(m.length, 3);
});

test('neighbour labels do not match', () => {
  const lines = ['6463', '6421', '6119', '6461'].map((t) => line(t));
  assert.equal(find(lines, '6461').length, 1);
  assert.equal(find(lines, '6462').length, 0);
});

// ---- OCR confusions ----

test('fuzzy look-alikes are accepted in numeric words', () => {
  assert.equal(f('6461', '646l').length, 1); // l -> 1
  assert.equal(f('6461', '646I').length, 1);
  assert.equal(f('6461', '646|').length, 1);
  assert.equal(f('1005', '1O05').length, 1);
  assert.equal(f('6085', '6O85').length, 1);
  assert.equal(f('6461', 'G461').length, 1);
  assert.equal(f('2461', 'Z461').length, 1);
  assert.equal(f('8461', 'B461').length, 1);
  assert.equal(f('5461', 'S461').length, 1);
  assert.equal(f('0461', 'D461').length, 1);
  assert.equal(f('6461', 'o461').length, 0); // o -> 0, so this is 0461, not 6461
  assert.equal(f('0461', 'o461').length, 1);
  assert.equal(f('6461', '646l')[0].fuzzy, true);
});

test('fuzzy can be disabled and is capped', () => {
  assert.equal(fNoFuzzy('6461', '646l').length, 0);
  assert.equal(f('6461', 'G46l').length, 0); // two substitutions in 4 digits: too loose
  assert.equal(f('461', '46l').length, 0); // short queries: exact only
});

test('fuzzy never fires inside words', () => {
  assert.equal(f('8115', 'BIS').length, 0);
  assert.equal(f('8115', 'BIS 15').length, 0);
  assert.equal(f('8461', 'AB461').length, 0);
  assert.equal(f('0461', 'DE461').length, 0);
  assert.equal(f('1234', 'SIZE 234').length, 0);
});

test('fuzzy needs real digits in the word', () => {
  assert.equal(f('5555', 'SSSS').length, 0);
  assert.equal(f('1000', 'lOOO').length, 0);
});

test('maxFuzzy scale', () => {
  assert.equal(maxFuzzy(1), 0);
  assert.equal(maxFuzzy(3), 0);
  assert.equal(maxFuzzy(4), 1);
  assert.equal(maxFuzzy(6), 1);
  assert.equal(maxFuzzy(7), 2);
  assert.equal(maxFuzzy(9), 2);
});

// ---- boxes ----

test('rotated text keeps corner geometry', () => {
  const q = (i) => quad(pt(i * 10, i * 10), pt(i * 10 + 10, i * 10 + 10), pt(i * 10 + 5, i * 10 + 20), pt(i * 10 - 5, i * 10 + 10));
  const l = { chars: [...'6461'].map((c, i) => ({ ch: c, box: q(i) })) };
  const m = find([l], '6461');
  assert.equal(m.length, 1);
  assert.deepEqual(m[0].box.tl, q(0).tl);
  assert.deepEqual(m[0].box.tr, q(3).tr);
  assert.deepEqual(m[0].box.br, q(3).br);
  assert.deepEqual(m[0].box.bl, q(0).bl);
});

test('sub match boxes only the number', () => {
  const m = f('4821', 'SN 4821 OK')[0];
  assert.equal(minX(m.box), 30);
  assert.equal(maxX(m.box), 70);
});

test('chars without a box (synthetic gaps) are tolerated', () => {
  const l = { chars: [{ ch: '6', box: quadOfRect(0, 0, 10, 20) }, { ch: ' ', box: null }, { ch: '4', box: quadOfRect(20, 0, 30, 20) }] };
  assert.equal(find([l], '64').length, 1);
});

test('label-like fixture', () => {
  const label = [
    line('6461', 100, 50, 20),
    line('PP 120x80 kg 25', 100, 80, 6),
    line('2026-12-11', 100, 95, 6),
  ];
  const shelf = label.concat(['6463', '6421', '6119'].map((s, i) => line(s, 300 + i * 200, 50, 20)));
  const m = find(shelf, '6461');
  assert.equal(m.length, 1);
  assert.equal(minX(m[0].box), 100);
  assert.equal(maxX(m[0].box), 180);
  assert.equal(minY(m[0].box), 50);
  assert.equal(find(shelf, '2026').length, 1);
  assert.equal(find(shelf, '6120').length, 0);
});
