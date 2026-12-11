// Tesseract.js wrapper: a small pool of OCR workers, fully self-hosted (worker, wasm core and model live in /vendor).

import Tesseract from '../vendor/tesseract/tesseract.esm.min.js';

const { createWorker } = Tesseract;
import { quadOfRect } from './geometry.js';

const base = new URL('../vendor/tesseract/', import.meta.url).href.replace(/\/$/, '');

/** Number of OCR workers: more is faster but every worker holds ~100+ MB of wasm heap, which iOS Safari punishes. */
export function defaultWorkerCount() {
  const forced = typeof location !== 'undefined' ? Number(new URLSearchParams(location.search).get('workers')) : 0; // ?workers=N for testing
  if (forced >= 1 && forced <= 8) return forced;
  const hc = (typeof navigator !== 'undefined' && navigator.hardwareConcurrency) || 2;
  const mobile = typeof navigator !== 'undefined' && /iPhone|iPad|Android/i.test(navigator.userAgent);
  return Math.max(1, Math.min(mobile ? 2 : 4, hc - 1));
}

/** Tesseract result -> lines of characters with boxes (tile-local pixels). A synthetic ' ' (no box) sits between words. */
export function resultToLines(data) {
  const lines = [];
  for (const block of data.blocks || []) {
    for (const para of block.paragraphs || []) {
      for (const line of para.lines || []) {
        const chars = [];
        (line.words || []).forEach((word, wi) => {
          if (wi > 0) chars.push({ ch: ' ', box: null });
          const syms = word.symbols && word.symbols.length ? word.symbols : null;
          if (syms) {
            for (const s of syms) {
              const b = s.bbox;
              const box = quadOfRect(b.x0, b.y0, b.x1, b.y1);
              for (const ch of s.text || '') chars.push({ ch, box });
            }
          } else {
            // no per-character boxes: spread the word box evenly over its characters
            const b = word.bbox, text = [...(word.text || '')], w = (b.x1 - b.x0) / Math.max(1, text.length);
            text.forEach((ch, i) => chars.push({ ch, box: quadOfRect(b.x0 + i * w, b.y0, b.x0 + (i + 1) * w, b.y1) }));
          }
        });
        if (chars.length) lines.push({ chars });
      }
    }
  }
  return lines;
}

export class OcrEngine {
  constructor(size = defaultWorkerCount()) {
    this.size = size;
    this.workers = [];
    this.idle = [];
    this.waiting = [];
    this.ready = null;
    this.onStatus = null;
  }

  /** Creates the workers (idempotent). */
  init() {
    if (!this.ready) {
      this.ready = (async () => {
        const make = async () => {
          const w = await createWorker('eng', 1 /* LSTM only */, {
            workerPath: `${base}/worker.min.js`,
            corePath: `${base}/core`,
            langPath: `${base}/lang`,
            gzip: true,
            cacheMethod: 'none', // the service worker / HTTP cache already keeps the model
            workerBlobURL: true,
            logger: () => {},
            errorHandler: (e) => console.warn('ocr worker', e),
          });
          await w.setParameters({
            tessedit_pageseg_mode: '11', // sparse text: finds labels scattered over a shelf photo
            user_defined_dpi: '300',
          });
          return w;
        };
        // first worker alone (so the wasm is fetched/compiled once), the rest in parallel
        const first = await make();
        const rest = await Promise.all(Array.from({ length: this.size - 1 }, make));
        this.workers = [first, ...rest];
        this.idle = [...this.workers];
      })().catch((e) => { this.ready = null; throw e; });
    }
    return this.ready;
  }

  async _acquire() {
    if (this.idle.length) return this.idle.pop();
    return new Promise((res) => this.waiting.push(res));
  }
  _release(w) {
    const next = this.waiting.shift();
    if (next) next(w); else this.idle.push(w);
  }

  /** OCR of an encoded image (BMP/PNG/JPEG bytes) -> lines. */
  async recognize(bytes) {
    await this.init();
    const w = await this._acquire();
    try {
      const r = await w.recognize(bytes, {}, { blocks: true });
      return resultToLines(r.data);
    } finally {
      this._release(w);
    }
  }

  async terminate() {
    const ws = this.workers;
    this.workers = []; this.idle = []; this.ready = null;
    await Promise.all(ws.map((w) => w.terminate().catch(() => {})));
  }
}
