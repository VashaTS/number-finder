// Optional live mode: rear camera video, one OCR pass at a time on a downscaled frame, red boxes over the video.
// Frames are low resolution compared with a photo, so this is for close-ups; TAKE PHOTO is the quality path.

import { CoverTransform, maxX, minX, maxY, minY } from './geometry.js';
import { MatchSmoother } from './tiling.js';
import { find } from './matcher.js';
import { encodeGrayBmp } from './scan.js';

const SVG_NS = 'http://www.w3.org/2000/svg';
const FRAME_LONG_SIDE = 1280;

export class LiveMode {
  constructor({ video, svg, engine, getQuery, onResult, onError }) {
    Object.assign(this, { video, svg, engine, getQuery, onResult, onError });
    this.smoother = new MatchSmoother(2500);
    this.running = false;
    this.stream = null;
    this.canvas = document.createElement('canvas');
    this.lastMs = 0;
  }

  async start() {
    try {
      this.stream = await navigator.mediaDevices.getUserMedia({
        audio: false,
        video: { facingMode: { ideal: 'environment' }, width: { ideal: 1920 }, height: { ideal: 1080 } },
      });
    } catch (e) {
      this.onError(e);
      return false;
    }
    this.video.srcObject = this.stream;
    this.video.setAttribute('playsinline', '');
    this.video.muted = true;
    await this.video.play().catch(() => {});
    this.running = true;
    this.smoother.reset();
    this._loop();
    return true;
  }

  stop() {
    this.running = false;
    if (this.stream) this.stream.getTracks().forEach((t) => t.stop());
    this.stream = null;
    this.video.srcObject = null;
    this.svg.replaceChildren();
  }

  async _loop() {
    while (this.running) {
      const v = this.video;
      if (!v.videoWidth) { await new Promise((r) => setTimeout(r, 100)); continue; }
      const t0 = performance.now();
      try {
        const k = Math.min(1, FRAME_LONG_SIDE / Math.max(v.videoWidth, v.videoHeight));
        const w = Math.round(v.videoWidth * k), h = Math.round(v.videoHeight * k);
        const c = this.canvas;
        c.width = w; c.height = h;
        const ctx = c.getContext('2d', { willReadFrequently: true });
        ctx.drawImage(v, 0, 0, w, h);
        const lines = await this.engine.recognize(encodeGrayBmp(ctx.getImageData(0, 0, w, h)));
        if (!this.running) break;
        const q = this.getQuery();
        const matches = q ? find(lines, q) : [];
        const shown = this.smoother.update(performance.now(), matches);
        this._draw(shown, w, h, k);
        this.lastMs = Math.round(performance.now() - t0);
        this.onResult(shown.length, this.lastMs);
      } catch (e) {
        console.warn('live frame failed', e);
        await new Promise((r) => setTimeout(r, 300));
      }
    }
  }

  _draw(matches, fw, fh) {
    const rect = this.video.getBoundingClientRect();
    const tf = new CoverTransform(fw, fh, rect.width, rect.height);
    this.svg.setAttribute('viewBox', `0 0 ${rect.width} ${rect.height}`);
    this.svg.replaceChildren();
    for (const m of matches) {
      const a = tf.map({ x: minX(m.box), y: minY(m.box) }), b = tf.map({ x: maxX(m.box), y: maxY(m.box) });
      const pad = Math.max(4, (b.y - a.y) * 0.35);
      const r = document.createElementNS(SVG_NS, 'rect');
      r.setAttribute('x', a.x - pad); r.setAttribute('y', a.y - pad);
      r.setAttribute('width', b.x - a.x + 2 * pad); r.setAttribute('height', b.y - a.y + 2 * pad);
      r.setAttribute('class', 'hit');
      this.svg.append(r);
    }
  }
}
