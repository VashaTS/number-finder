// Port of Tiling.kt / MatchSmoother.kt: tile grid, merge of per-tile results, scan stage plan.

import { find, lineQuad, lineText } from './matcher.js';
import { quadMap, pt, minX, maxX, minY, maxY } from './geometry.js';

export const irect = (x, y, w, h) => ({ x, y, w, h, right: x + w, bottom: y + h });

/** Splits a big picture into overlapping tiles so small text stays at a size the OCR handles well. */
export const TileGrid = {
  /** (start, length) pairs covering [0,total) with tiles of at most `tile` and at least `overlap` shared between neighbours. */
  axis(total, tile, overlap) {
    if (!(tile > overlap && overlap >= 0)) throw new Error('tile must be larger than overlap');
    if (total <= tile) return [[0, total]];
    const step = tile - overlap;
    const n = Math.ceil((total - tile) / step) + 1;
    // spread evenly so the last tile ends exactly at total and every overlap is >= overlap
    return Array.from({ length: n }, (_, i) => [Math.floor(((total - tile) * i) / (n - 1)), tile]);
  },

  tiles(width, height, tile, overlap) {
    const xs = this.axis(width, tile, overlap);
    const ys = this.axis(height, tile, overlap);
    const out = [];
    for (const [y, h] of ys) for (const [x, w] of xs) out.push(irect(x, y, Math.min(w, width), Math.min(h, height)));
    return out;
  },
};

export const ScanMerger = {
  /** Text hugging a cut edge of a tile may be truncated (e.g. "64915" cut to "6491"), so such matches are ignored. */
  CUT_MARGIN: 6,

  /** Maps tile-local OCR lines to full-picture pixels: p * (sx, sy) + (ox, oy). */
  transformLines(lines, sx, sy, ox, oy) {
    return lines.map((l) => ({
      chars: l.chars.map((c) => ({ ch: c.ch, box: c.box && quadMap(c.box, (p) => pt(p.x * sx + ox, p.y * sy + oy)) })),
    }));
  },

  touchesCutEdge(box, tile, imageW, imageH, margin = ScanMerger.CUT_MARGIN) {
    return (tile.x > 0 && minX(box) < tile.x + margin) ||
      (tile.y > 0 && minY(box) < tile.y + margin) ||
      (tile.right < imageW && maxX(box) > tile.right - margin) ||
      (tile.bottom < imageH && maxY(box) > tile.bottom - margin);
  },

  /** Intersection area over the smaller of the two areas, on axis-aligned bounds. */
  overlapRatio(a, b) {
    const iw = Math.min(maxX(a), maxX(b)) - Math.max(minX(a), minX(b));
    const ih = Math.min(maxY(a), maxY(b)) - Math.max(minY(a), minY(b));
    if (iw <= 0 || ih <= 0) return 0;
    const areaA = (maxX(a) - minX(a)) * (maxY(a) - minY(a));
    const areaB = (maxX(b) - minX(b)) * (maxY(b) - minY(b));
    const m = Math.min(areaA, areaB);
    return m <= 0 ? 0 : (iw * ih) / m;
  },

  /** Keeps one match per physical spot; an exact (non-fuzzy) reading wins over a look-alike one. */
  dedupeMatches(all, minOverlap = 0.5) {
    const out = [];
    for (const m of all) {
      const i = out.findIndex((o) => this.overlapRatio(o.box, m.box) >= minOverlap);
      if (i < 0) out.push(m);
      else if (out[i].fuzzy && !m.fuzzy) out[i] = m;
    }
    return out;
  },

  dedupeLines(all) {
    const out = [];
    for (const l of all) {
      const q = lineQuad(l);
      if (!q) continue;
      const t = lineText(l);
      const dup = out.some((o) => lineText(o) === t && this.overlapRatio(lineQuad(o), q) >= 0.5);
      if (!dup) out.push(l);
    }
    return out;
  },

  /** results: [{tile, lines}] with lines already in full-picture pixels. */
  merge(results, query, imageW, imageH, allowFuzzy = true, withLines = true) {
    const matches = [], lines = [];
    for (const r of results) {
      for (const m of find(r.lines, query, allowFuzzy)) {
        // Web deviation from the Android port: a character cut by the tile edge leaves a fragment that can sit more than
        // 6 px from the edge ("26463" cut to "6463" with the 2 missing), so the margin is at least one text height.
        const margin = Math.max(this.CUT_MARGIN, maxY(m.box) - minY(m.box));
        if (!this.touchesCutEdge(m.box, r.tile, imageW, imageH, margin)) matches.push(m);
      }
      if (withLines) {
        for (const l of r.lines) {
          const q = lineQuad(l);
          if (q && !this.touchesCutEdge(q, r.tile, imageW, imageH)) lines.push(l);
        }
      }
    }
    return { matches: this.dedupeMatches(matches), lines: withLines ? this.dedupeLines(lines) : [] };
  },
};

/** Smallest power of two so that the longer side, divided by it, is at most maxLongSide. */
export function sampleFor(longSide, maxLongSide) {
  let s = 1;
  while (longSide / s > maxLongSide) s *= 2;
  return s;
}

export const Stage = { COARSE: 'coarse', FULL: 'full', DEEP: 'deep' };

/**
 * Scan passes, cheapest first. One pass = tiles of tileFull x tileFull full-resolution pixels, drawn at 1/sample,
 * then scaled by upscale before OCR. COARSE also OCRs a downscaled overview of the whole picture.
 */
export const StagePlan = {
  BITMAP_TILE: 1280,        // pixels handed to the OCR per tile edge
  BITMAP_OVERLAP: 256,
  MAX_COARSE_LONG_SIDE: 4608,
  DEEP_MAX_LONG_SIDE: 5000, // 2x upscaling a 50 MP picture would mean >100 tiles
  DEEP_TILE: 768,
  DEEP_OVERLAP: 160,

  stages(w, h) {
    const long = Math.max(w, h);
    const s0 = sampleFor(long, this.MAX_COARSE_LONG_SIDE);
    const out = [{ stage: Stage.COARSE, sample: s0, tileFull: this.BITMAP_TILE * s0, overlapFull: this.BITMAP_OVERLAP * s0, upscale: 1, overview: true }];
    // The picture is bigger than the coarse pass can see: a second pass at full resolution, so nothing is thrown away.
    if (s0 > 1) out.push({ stage: Stage.FULL, sample: 1, tileFull: this.BITMAP_TILE, overlapFull: this.BITMAP_OVERLAP, upscale: 1, overview: false });
    // Tiny text: 2x upscaled half-size tiles.
    if (long <= this.DEEP_MAX_LONG_SIDE) out.push({ stage: Stage.DEEP, sample: 1, tileFull: this.DEEP_TILE, overlapFull: this.DEEP_OVERLAP, upscale: 2, overview: false });
    return out;
  },

  /** What to run for a fresh scan: everything but DEEP (which is offered after, or run when nothing was found). */
  fresh(w, h) { return this.stages(w, h).filter((s) => s.stage !== Stage.DEEP); },
};

/** OCR on a moving camera misses a frame now and then; keeps the last non-empty result for holdMs after matches disappear. */
export class MatchSmoother {
  constructor(holdMs = 800) { this.holdMs = holdMs; this.reset(); }
  update(now, matches) {
    if (matches.length) { this.last = matches; this.lastNonEmptyAt = now; return matches; }
    if (this.last.length && now - this.lastNonEmptyAt <= this.holdMs) return this.last;
    this.last = [];
    return [];
  }
  reset() { this.last = []; this.lastNonEmptyAt = -Infinity; }
}
