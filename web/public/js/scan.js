// Photo pipeline: decode (EXIF-aware), tile, preprocess, OCR, merge.

import { ScanMerger, StagePlan, TileGrid, irect, Stage } from './tiling.js';

const MAX_DISPLAY_LONG_SIDE = 4096;
const OVERVIEW_LONG_SIDE = 2048;

/** Is this canvas operation OK on iOS (max ~16.7 MP per canvas)? We never create anything beyond 2560x2560. */
function makeCanvas(w, h) {
  const c = document.createElement('canvas');
  c.width = w; c.height = h;
  return c;
}

async function imgElement(file) {
  const url = URL.createObjectURL(file);
  try {
    const img = new Image();
    img.decoding = 'async';
    img.src = url;
    await img.decode();
    return img;
  } finally {
    // keep url alive until decode is done; revoke afterwards (decoded image stays valid)
    setTimeout(() => URL.revokeObjectURL(url), 0);
  }
}

/**
 * Decodes a picture file with its EXIF orientation applied (what you see in the gallery is what we OCR).
 * @returns {{source: ImageBitmap|HTMLImageElement, width: number, height: number, close(): void}}
 */
export async function loadPhoto(file) {
  let bmp = null;
  try {
    bmp = await createImageBitmap(file, { imageOrientation: 'from-image' });
  } catch (e) {
    bmp = null;
  }
  let img = null;
  try { img = await imgElement(file); } catch (e) { img = null; }

  if (bmp && img && bmp.width === img.naturalHeight && bmp.height === img.naturalWidth && bmp.width !== bmp.height) {
    // this browser ignored EXIF in createImageBitmap: take the orientation the <img> shows
    try { bmp.close(); bmp = await createImageBitmap(img); } catch (e) { /* keep going with img */ bmp = null; }
  }
  if (bmp) return { source: bmp, width: bmp.width, height: bmp.height, close: () => bmp.close() };
  if (img) return { source: img, width: img.naturalWidth, height: img.naturalHeight, close() {} };
  throw new Error('decode failed');
}

/** A JPEG of the photo for on-screen display (long side <= 4096, drawn in one go: 4096x3072 = 12.6 MP, below the iOS cap). */
export async function makeDisplayBlob(photo) {
  const k = Math.min(1, MAX_DISPLAY_LONG_SIDE / Math.max(photo.width, photo.height));
  const w = Math.round(photo.width * k), h = Math.round(photo.height * k);
  const c = makeCanvas(w, h);
  c.getContext('2d').drawImage(photo.source, 0, 0, w, h);
  const blob = await new Promise((res) => c.toBlob(res, 'image/jpeg', 0.92));
  c.width = c.height = 1;
  return { blob, width: w, height: h };
}

/**
 * Greyscale + contrast stretch (1st..99th percentile) -> 8-bit BMP bytes, which the OCR reads without PNG/JPEG decoding.
 * Blue labels: luma keeps white-on-blue and black-on-light-blue both well separated.
 */
export function encodeGrayBmp(imageData) {
  const { width: w, height: h, data } = imageData;
  const n = w * h;
  const gray = new Uint8Array(n);
  const hist = new Uint32Array(256);
  for (let i = 0, p = 0; i < n; i++, p += 4) {
    const g = (data[p] * 77 + data[p + 1] * 150 + data[p + 2] * 29) >> 8;
    gray[i] = g; hist[g]++;
  }
  let lo = 0, hi = 255, acc = 0;
  const cut = n * 0.01;
  for (let v = 0; v < 256; v++) { acc += hist[v]; if (acc >= cut) { lo = v; break; } }
  acc = 0;
  for (let v = 255; v >= 0; v--) { acc += hist[v]; if (acc >= cut) { hi = v; break; } }
  const range = Math.max(1, hi - lo);
  const stretch = range < 200; // flat picture: spread it
  const rowSize = (w + 3) & ~3;
  const pixOff = 14 + 40 + 1024;
  const out = new Uint8Array(pixOff + rowSize * h);
  const dv = new DataView(out.buffer);
  out[0] = 0x42; out[1] = 0x4d;
  dv.setUint32(2, out.length, true);
  dv.setUint32(10, pixOff, true);
  dv.setUint32(14, 40, true);
  dv.setInt32(18, w, true);
  dv.setInt32(22, h, true); // positive = bottom-up
  dv.setUint16(26, 1, true);
  dv.setUint16(28, 8, true);
  dv.setUint32(34, rowSize * h, true);
  dv.setUint32(46, 256, true);
  for (let i = 0; i < 256; i++) { const o = 54 + i * 4; out[o] = out[o + 1] = out[o + 2] = i; }
  for (let y = 0; y < h; y++) {
    const src = (h - 1 - y) * w, dst = pixOff + y * rowSize;
    if (stretch) {
      for (let x = 0; x < w; x++) { const v = ((gray[src + x] - lo) * 255) / range; out[dst + x] = v < 0 ? 0 : v > 255 ? 255 : v; }
    } else out.set(gray.subarray(src, src + w), dst);
  }
  return out;
}

/** Draws a region of the photo (full-resolution rect) scaled to outW x outH onto a reusable canvas and returns BMP bytes. */
function renderRegion(photo, rect, outW, outH, canvas) {
  if (canvas.width !== outW || canvas.height !== outH) { canvas.width = outW; canvas.height = outH; }
  const ctx = canvas.getContext('2d', { willReadFrequently: true });
  ctx.imageSmoothingEnabled = true;
  ctx.imageSmoothingQuality = 'high';
  ctx.drawImage(photo.source, rect.x, rect.y, rect.w, rect.h, 0, 0, outW, outH);
  return encodeGrayBmp(ctx.getImageData(0, 0, outW, outH));
}

/** All that is kept from a photo so the query can change and deeper passes can be added without redoing earlier work. */
export class ScanSession {
  constructor(photo, engine) {
    this.photo = photo;
    this.engine = engine;
    this.results = [];            // [{tile, lines}] lines in full-photo pixels
    this.stagesDone = new Set();
    this.stageMs = {};
    this.failedTiles = 0;
  }

  remaining() { return StagePlan.stages(this.photo.width, this.photo.height).filter((s) => !this.stagesDone.has(s.stage)); }
  /** withLines: also the de-duplicated list of every recognised line (debug view only; it is O(n^2) on busy photos). */
  merged(query, withLines = false) { return ScanMerger.merge(this.results, query, this.photo.width, this.photo.height, true, withLines); }

  /**
   * Runs the given stage specs in order. After each pass, if stopWhenFound and getQuery() matches something, the rest is skipped.
   * onProgress(stage, done, total); onUpdate() after every tile.
   */
  async run(specs, { getQuery, stopWhenFound, onProgress, onUpdate, cancelled }) {
    const { photo } = this;
    for (const spec of specs) {
      if (cancelled()) return;
      const t0 = performance.now();
      const tiles = TileGrid.tiles(photo.width, photo.height, spec.tileFull, spec.overlapFull);
      const jobs = tiles.map((rect) => {
        const outW = Math.max(1, Math.round((rect.w / spec.sample) * spec.upscale));
        const outH = Math.max(1, Math.round((rect.h / spec.sample) * spec.upscale));
        return { rect, outW, outH };
      });
      if (spec.overview) {
        const k = Math.min(1, OVERVIEW_LONG_SIDE / Math.max(photo.width, photo.height));
        jobs.unshift({ rect: irect(0, 0, photo.width, photo.height), outW: Math.round(photo.width * k), outH: Math.round(photo.height * k) });
      }
      const total = jobs.length;
      let next = 0, done = 0;
      onProgress(spec.stage, 0, total);
      const lane = async () => {
        const canvas = makeCanvas(1, 1);
        while (!cancelled()) {
          const i = next++;
          if (i >= total) break;
          const { rect, outW, outH } = jobs[i];
          try {
            const bytes = renderRegion(photo, rect, outW, outH, canvas);
            const lines = await this.engine.recognize(bytes);
            this.results.push({
              tile: rect,
              lines: ScanMerger.transformLines(lines, rect.w / outW, rect.h / outH, rect.x, rect.y),
            });
          } catch (e) {
            console.warn('tile failed', e);
            this.failedTiles++;
          }
          onProgress(spec.stage, ++done, total);
          onUpdate();
        }
        canvas.width = canvas.height = 1;
      };
      await Promise.all(Array.from({ length: this.engine.size }, lane));
      if (cancelled()) return;
      this.stagesDone.add(spec.stage);
      this.stageMs[spec.stage] = Math.round(performance.now() - t0);
      const q = getQuery();
      if (stopWhenFound && q && this.merged(q).matches.length) return;
    }
  }
}

export { Stage };
