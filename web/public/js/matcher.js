// Port of DigitMatcher.kt (Android) - same rules, same tests.
//
//  - Spaces, dots, commas and dashes between digits are ignored ("48 21", "48.21", "48-21" match).
//  - Tolerates the common OCR digit confusions O/o/D->0, I/l/|->1, S->5, B->8, Z->2, G->6, but only when safe:
//    the confusable letter must sit in a "word" made only of digits and look-alikes (so "ABS" or "BIS" never
//    light up), and the number of substituted characters is capped (see maxFuzzy).
//  - A match must be a whole number: never inside a longer digit string (6461 vs 64615).
//  - Any other letter breaks a sequence, so digits from different words never join across a letter.
//  - Only the matching characters are boxed: a quad from the first to the last matched character.

import { quad } from './geometry.js';

/** @typedef {{ch: string, box: object|null}} OcrChar */
/** @typedef {{chars: OcrChar[]}} OcrLine */

const DIGIT = 0, LOOKALIKE = 1, SEPARATOR = 2, OTHER = 3;

const lookalike = new Map(Object.entries({
  O: '0', o: '0', D: '0',
  I: '1', l: '1', '|': '1',
  S: '5',
  B: '8',
  Z: '2',
  G: '6',
}));

const separators = new Set([' ', '.', ',', '-', '\u2013', '\u2014', '\u2212', '\u00A0', '\u2009']);

function kind(c) {
  if (c >= '0' && c <= '9') return DIGIT;
  if (lookalike.has(c)) return LOOKALIKE;
  if (separators.has(c)) return SEPARATOR;
  return OTHER;
}

/** Max number of look-alike substitutions allowed in one match of queryLength digits. */
export function maxFuzzy(queryLength) { return Math.floor((queryLength - 1) / 3); } // 1-3 -> 0, 4-6 -> 1, 7-9 -> 2

/** Keeps only the ASCII digits of what the user typed. */
export function normalizeQuery(input) { return [...String(input)].filter((c) => c >= '0' && c <= '9').join(''); }

export const lineText = (line) => line.chars.map((c) => c.ch).join('');

/** Box around the whole line (first char's left edge to last char's right edge), or null. */
export function lineQuad(line) {
  const a = line.chars.find((c) => c.box)?.box;
  let b = null;
  for (let i = line.chars.length - 1; i >= 0; i--) if (line.chars[i].box) { b = line.chars[i].box; break; }
  if (!a || !b) return null;
  return quad(a.tl, b.tr, b.br, a.bl);
}

/** @returns {{box: object, fuzzy: boolean}[]} */
export function find(lines, rawQuery, allowFuzzy = true) {
  const query = normalizeQuery(rawQuery);
  if (!query) return [];
  const out = [];
  for (const line of lines) findInLine(line, query, allowFuzzy, out);
  return out;
}

function findInLine(line, query, allowFuzzy, out) {
  const chars = line.chars;
  const kinds = chars.map((c) => kind(c.ch));

  // Split the line into runs (stretches without separators); look-alikes are trusted only in runs made of
  // digits + look-alikes with at least one real digit.
  const trusted = new Array(chars.length).fill(false);
  let i = 0;
  while (i < chars.length) {
    if (kinds[i] === SEPARATOR) { i++; continue; }
    let j = i, onlyNumeric = true, hasDigit = false;
    while (j < chars.length && kinds[j] !== SEPARATOR) {
      if (kinds[j] === DIGIT) hasDigit = true;
      else if (kinds[j] !== LOOKALIKE) onlyNumeric = false;
      j++;
    }
    if (onlyNumeric && hasDigit) for (let k = i; k < j; k++) trusted[k] = true;
    i = j;
  }

  // Does the raw character at idx belong to a number (so a match touching it is only part of a longer number)?
  const continues = (idx) =>
    idx >= 0 && idx < chars.length && (kinds[idx] === DIGIT || (kinds[idx] === LOOKALIKE && trusted[idx]));

  let segment = [];
  const flush = () => { matchSegment(segment, query, chars, allowFuzzy, continues, out); segment = []; };
  for (let k = 0; k < chars.length; k++) {
    switch (kinds[k]) {
      case DIGIT: segment.push({ digit: chars[k].ch, fuzzy: false, index: k }); break;
      case LOOKALIKE:
        if (allowFuzzy && trusted[k]) segment.push({ digit: lookalike.get(chars[k].ch), fuzzy: true, index: k });
        else flush();
        break;
      case SEPARATOR: break;
      default: flush();
    }
  }
  flush();
}

function matchSegment(seg, query, chars, allowFuzzy, continues, out) {
  const n = query.length;
  if (seg.length < n) return;
  const cap = allowFuzzy ? maxFuzzy(n) : 0;
  let s = 0;
  while (s + n <= seg.length) {
    let fuzzy = 0, ok = true;
    for (let q = 0; q < n; q++) {
      const t = seg[s + q];
      if (t.digit !== query[q]) { ok = false; break; }
      if (t.fuzzy) fuzzy++;
    }
    // Whole-token rule: the match must not touch further digits (6461 is not found inside 64615 or 26461).
    // Separators are ignored *inside* a match but end the token at its edges ("6461 5" has token 6461).
    const wholeToken = ok && !continues(seg[s].index - 1) && !continues(seg[s + n - 1].index + 1);
    if (ok && wholeToken && fuzzy <= cap) {
      const box = boxOf(chars, seg[s].index, seg[s + n - 1].index);
      if (box) out.push({ box, fuzzy: fuzzy > 0 });
      s += n; // non-overlapping
    } else {
      s++;
    }
  }
}

/** Quad spanning characters first..last of a line (first char's left edge, last char's right edge). */
export function boxOf(chars, first, last) {
  const a = chars[first].box, b = chars[last].box;
  if (!a || !b) return null;
  return quad(a.tl, b.tr, b.br, a.bl);
}
