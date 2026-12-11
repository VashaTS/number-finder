// Pan / pinch-zoom viewer: an <img> (the photo) and an <svg> overlay (boxes) share one transformed element.

import { minX, maxX, minY, maxY } from './geometry.js';

const SVG_NS = 'http://www.w3.org/2000/svg';

export class PhotoViewer {
  /** @param {HTMLElement} root container (overflow hidden, touch-action none) */
  constructor(root) {
    this.root = root;
    this.stage = document.createElement('div');
    this.stage.className = 'vstage';
    this.img = document.createElement('img');
    this.img.alt = '';
    this.img.draggable = false;
    this.svg = document.createElementNS(SVG_NS, 'svg');
    this.stage.append(this.img, this.svg);
    root.append(this.stage);
    this.s = 1; this.tx = 0; this.ty = 0;
    this.imgW = 0; this.imgH = 0;      // photo size in photo pixels (what boxes are in)
    this.fitW = 0; this.fitH = 0;      // size of the stage at scale 1, in CSS px
    this.pointers = new Map();
    this.lastTap = 0;
    this._bind();
    new ResizeObserver(() => this.layout(false)).observe(root);
  }

  async setPhoto(url, photoW, photoH) {
    this.imgW = photoW; this.imgH = photoH;
    this.svg.setAttribute('viewBox', `0 0 ${photoW} ${photoH}`);
    this.svg.replaceChildren();
    await new Promise((res) => { this.img.onload = this.img.onerror = res; this.img.src = url; });
    this.layout(true);
  }

  clear() {
    this.img.removeAttribute('src');
    this.svg.replaceChildren();
    this.imgW = this.imgH = 0;
  }

  layout(reset) {
    if (!this.imgW) return;
    const cw = this.root.clientWidth, ch = this.root.clientHeight;
    if (!cw || !ch) return;
    const k = Math.min(cw / this.imgW, ch / this.imgH);
    this.fitW = this.imgW * k; this.fitH = this.imgH * k;
    this.stage.style.width = this.fitW + 'px';
    this.stage.style.height = this.fitH + 'px';
    if (reset) { this.s = 1; }
    this._clamp(); this._apply();
  }

  get maxScale() { return Math.max(4, (this.imgW / Math.max(1, this.fitW)) * 3); }

  _clamp() {
    const cw = this.root.clientWidth, ch = this.root.clientHeight;
    this.s = Math.min(this.maxScale, Math.max(1, this.s));
    const w = this.fitW * this.s, h = this.fitH * this.s;
    this.tx = w <= cw ? (cw - w) / 2 : Math.min(0, Math.max(cw - w, this.tx));
    this.ty = h <= ch ? (ch - h) / 2 : Math.min(0, Math.max(ch - h, this.ty));
  }
  _apply() { this.stage.style.transform = `translate(${this.tx}px, ${this.ty}px) scale(${this.s})`; this._padHits(); }

  /** Zoom by factor f keeping the screen point (cx, cy) (relative to root) fixed. */
  _zoomAt(f, cx, cy) {
    const ns = Math.min(this.maxScale, Math.max(1, this.s * f));
    const k = ns / this.s;
    this.tx = cx - (cx - this.tx) * k;
    this.ty = cy - (cy - this.ty) * k;
    this.s = ns;
    this._clamp(); this._apply();
  }

  /** Zooms so that a photo-pixel box fills about 45% of the view width, centred. */
  zoomToBox(box, animate = true) {
    if (!this.imgW) return;
    const bw = Math.max(1, maxX(box) - minX(box));
    const cw = this.root.clientWidth, ch = this.root.clientHeight;
    const photoToCss = this.fitW / this.imgW;
    const target = Math.min(this.maxScale, Math.max(1.5, (cw * 0.45) / (bw * photoToCss)));
    const cx = ((minX(box) + maxX(box)) / 2) * photoToCss, cy = ((minY(box) + maxY(box)) / 2) * photoToCss;
    this.s = target;
    this.tx = cw / 2 - cx * target;
    this.ty = ch / 2 - cy * target;
    this._clamp();
    if (animate) { this.stage.classList.add('anim'); setTimeout(() => this.stage.classList.remove('anim'), 350); }
    this._apply();
  }

  resetZoom() { this.s = 1; this._clamp(); this.stage.classList.add('anim'); setTimeout(() => this.stage.classList.remove('anim'), 350); this._apply(); }

  /** matches: [{box, fuzzy}], lines: yellow debug boxes (or null) */
  setOverlay(matches, debugLines) {
    this.svg.replaceChildren();
    this.dbg = [];
    const mk = (tag, attrs) => { const e = document.createElementNS(SVG_NS, tag); for (const k in attrs) e.setAttribute(k, attrs[k]); this.svg.append(e); return e; };
    for (const l of debugLines || []) {
      const a = l.chars.find((c) => c.box)?.box;
      let b = null;
      for (let i = l.chars.length - 1; i >= 0; i--) if (l.chars[i].box) { b = l.chars[i].box; break; }
      if (!a || !b) continue;
      this.dbg.push(mk('rect', { x: a.tl.x, y: a.tl.y, width: Math.max(1, b.tr.x - a.tl.x), height: Math.max(1, b.bl.y - a.tl.y), class: 'dbg' }));
    }
    this.hits = [];
    for (const m of matches) {
      const e = mk('rect', { class: m.fuzzy ? 'hit fuzzy' : 'hit' });
      this.hits.push({ e, box: m.box });
    }
    this._padHits();
  }

  /** Box padding: 35% of the text height, but never less than ~9 screen px, so a match stays visible when zoomed out. */
  _padHits() {
    if (!this.hits || !this.imgW) return;
    const photoToScreen = (this.fitW / this.imgW) * this.s || 1;
    // (vector-effect: non-scaling-stroke ignores the CSS transform of the stage, so stroke widths are set here)
    const stroke = 3 / photoToScreen;
    for (const d of this.dbg || []) d.setAttribute('stroke-width', 1.5 / photoToScreen);
    for (const { e, box } of this.hits) {
      e.setAttribute('stroke-width', stroke);
      if (e.classList.contains('fuzzy')) e.setAttribute('stroke-dasharray', `${stroke * 2} ${stroke}`);
      const h = Math.max(maxY(box) - minY(box), 4);
      const pad = Math.max(h * 0.35, 9 / photoToScreen);
      e.setAttribute('x', minX(box) - pad);
      e.setAttribute('y', minY(box) - pad);
      e.setAttribute('width', maxX(box) - minX(box) + 2 * pad);
      e.setAttribute('height', h + 2 * pad);
      e.setAttribute('rx', pad * 0.3);
    }
  }

  _bind() {
    const r = this.root;
    const rel = (e) => { const b = r.getBoundingClientRect(); return { x: e.clientX - b.left, y: e.clientY - b.top }; };
    r.addEventListener('pointerdown', (e) => {
      if (!this.imgW) return;
      r.setPointerCapture(e.pointerId);
      this.pointers.set(e.pointerId, rel(e));
      this.moved = false;
      if (this.pointers.size === 1) {
        const now = Date.now();
        if (now - this.lastTap < 300) { // double tap: zoom in / out
          const p = rel(e);
          if (this.s > 1.2) this.resetZoom(); else { this.stage.classList.add('anim'); setTimeout(() => this.stage.classList.remove('anim'), 350); this._zoomAt(3, p.x, p.y); }
          this.lastTap = 0;
        } else this.lastTap = now;
      }
    });
    r.addEventListener('pointermove', (e) => {
      if (!this.pointers.has(e.pointerId)) return;
      const p = rel(e), old = this.pointers.get(e.pointerId);
      if (this.pointers.size === 1) {
        this.tx += p.x - old.x; this.ty += p.y - old.y;
        this._clamp(); this._apply();
      } else if (this.pointers.size === 2) {
        const [a, b] = [...this.pointers.entries()];
        const other = a[0] === e.pointerId ? b[1] : a[1];
        const d0 = Math.hypot(old.x - other.x, old.y - other.y), d1 = Math.hypot(p.x - other.x, p.y - other.y);
        const c0 = { x: (old.x + other.x) / 2, y: (old.y + other.y) / 2 }, c1 = { x: (p.x + other.x) / 2, y: (p.y + other.y) / 2 };
        this.tx += c1.x - c0.x; this.ty += c1.y - c0.y;
        if (d0 > 0) this._zoomAt(d1 / d0, c1.x, c1.y);
        else { this._clamp(); this._apply(); }
      }
      this.pointers.set(e.pointerId, p);
    });
    const up = (e) => { this.pointers.delete(e.pointerId); };
    r.addEventListener('pointerup', up);
    r.addEventListener('pointercancel', up);
    r.addEventListener('wheel', (e) => {
      if (!this.imgW) return;
      e.preventDefault();
      const p = rel(e);
      this._zoomAt(Math.exp(-e.deltaY * 0.0015), p.x, p.y);
    }, { passive: false });
  }
}
