// Plain geometry helpers (no DOM) so everything here can run under node for tests.

export const pt = (x, y) => ({ x, y });

/** A quadrilateral in clockwise order: top-left, top-right, bottom-right, bottom-left of the text. */
export const quad = (tl, tr, br, bl) => ({ tl, tr, br, bl });
export const quadOfRect = (l, t, r, b) => quad(pt(l, t), pt(r, t), pt(r, b), pt(l, b));
export const quadPoints = (q) => [q.tl, q.tr, q.br, q.bl];
export const quadMap = (q, f) => quad(f(q.tl), f(q.tr), f(q.br), f(q.bl));
export const minX = (q) => Math.min(...quadPoints(q).map((p) => p.x));
export const maxX = (q) => Math.max(...quadPoints(q).map((p) => p.x));
export const minY = (q) => Math.min(...quadPoints(q).map((p) => p.y));
export const maxY = (q) => Math.max(...quadPoints(q).map((p) => p.y));

/** Maps image coordinates onto a view that shows the image scaled to cover (centre-cropped), like CSS object-fit: cover. */
export class CoverTransform {
  constructor(imageW, imageH, viewW, viewH) {
    this.scale = Math.max(viewW / imageW, viewH / imageH);
    this.offsetX = (viewW - imageW * this.scale) / 2;
    this.offsetY = (viewH - imageH * this.scale) / 2;
  }
  map(p) { return pt(p.x * this.scale + this.offsetX, p.y * this.scale + this.offsetY); }
}
