package pl.vashats.numberfinder

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * Zoomable, pannable photo that never throws detail away: a small overview bitmap is shown while zoomed out, and as you zoom
 * in, sharp tiles are decoded from the full-resolution file (BitmapRegionDecoder) for exactly the part you are looking at.
 * Red match boxes (and optional yellow debug lines) are in full-resolution upright picture pixels.
 */
class ScanPhotoView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val density = resources.displayMetrics.density

    private var photo: PhotoFile? = null
    private var base: Bitmap? = null
    private var decoder: BitmapRegionDecoder? = null
    private var fullW = 1
    private var fullH = 1
    private var baseSample = 1f                   // full px per base-bitmap px

    private val m = Matrix()                      // full-picture px -> view px
    private var fit = 1f
    private var matches: List<Quad> = emptyList()
    private var debugLines: List<Pair<Quad, String>> = emptyList()
    private var info: String? = null
    private val infoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 11f * density; setShadowLayer(3f * density, 0f, 0f, Color.BLACK)
    }

    private data class Key(val sample: Int, val tx: Int, val ty: Int)
    private val cache = object : LruCache<Key, Bitmap>(64 * 1024 * 1024) {
        override fun sizeOf(key: Key, value: Bitmap) = value.byteCount
    }
    private val pending = HashSet<Key>()
    private val loader = Executors.newSingleThreadExecutor()
    @Volatile private var generation = 0

    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.RED; strokeWidth = 3f * density; strokeJoin = Paint.Join.ROUND
    }
    private val halo = Paint(stroke).apply { color = Color.WHITE; strokeWidth = 5.5f * density }
    private val debugStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.argb(200, 255, 235, 59); strokeWidth = 1.2f * density
    }
    private val debugText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 255, 235, 59); textSize = 10f * density; setShadowLayer(2f * density, 0f, 0f, Color.BLACK)
    }
    private val path = Path()
    private val pts = FloatArray(8)

    fun setPhoto(p: PhotoFile?, baseBitmap: Bitmap?) {
        generation++
        synchronized(this) { decoder?.recycle(); decoder = null }
        cache.evictAll(); pending.clear()
        photo = p; base = baseBitmap
        if (p != null && baseBitmap != null) {
            fullW = p.uprightW; fullH = p.uprightH
            baseSample = fullW.toFloat() / baseBitmap.width
            decoder = try { BitmapRegionDecoder.newInstance(p.path, false) } catch (e: Exception) { null }
        }
        resetView()
    }

    fun setMatches(q: List<Quad>) { matches = q; invalidate() }
    fun setDebugLines(l: List<Pair<Quad, String>>) { debugLines = l; invalidate() }
    fun setInfo(text: String?) { info = text; invalidate() }

    private fun resetView() {
        m.reset()
        if (photo != null && width > 0 && height > 0) {
            fit = min(width.toFloat() / fullW, height.toFloat() / fullH)
            m.postScale(fit, fit)
            m.postTranslate((width - fullW * fit) / 2f, (height - fullH * fit) / 2f)
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); resetView() }

    private fun currentScale(): Float { val v = FloatArray(9); m.getValues(v); return v[Matrix.MSCALE_X] }
    private fun maxScale() = max(fit * 8f, 4f)

    private fun constrain() {
        val v = FloatArray(9); m.getValues(v)
        val s = v[Matrix.MSCALE_X]
        val w = fullW * s; val h = fullH * s
        var tx = v[Matrix.MTRANS_X]; var ty = v[Matrix.MTRANS_Y]
        tx = if (w <= width) (width - w) / 2f else tx.coerceIn(width - w, 0f)
        ty = if (h <= height) (height - h) / 2f else ty.coerceIn(height - h, 0f)
        v[Matrix.MTRANS_X] = tx; v[Matrix.MTRANS_Y] = ty
        m.setValues(v)
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val target = (currentScale() * d.scaleFactor).coerceIn(fit, maxScale())
            val f = target / currentScale()
            m.postScale(f, f, d.focusX, d.focusY)
            constrain(); invalidate()
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaleDetector.isInProgress) return false
            m.postTranslate(-dx, -dy); constrain(); invalidate(); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val s = currentScale()
            if (s > fit * 1.2f) resetView()
            else { val f = min(maxScale(), fit * 4f) / s; m.postScale(f, f, e.x, e.y); constrain(); invalidate() }
            return true
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(e)
        gestures.onTouchEvent(e)
        return true
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        generation++
        synchronized(this) { decoder?.recycle(); decoder = null }
        loader.shutdownNow()
    }

    // ---- drawing ----

    override fun onDraw(canvas: Canvas) {
        val b = base ?: return
        // 1) overview bitmap (always available, blurry when zoomed in)
        canvas.save()
        canvas.concat(m)
        canvas.scale(baseSample, baseSample)
        canvas.drawBitmap(b, 0f, 0f, bmpPaint)
        canvas.restore()

        // 2) sharp tiles from the full-resolution file for the visible part
        drawTiles(canvas)

        for ((q, text) in debugLines) {
            val p = mapQuad(q)
            drawPath(canvas, p, debugStroke, 0f)
            canvas.drawText(text, min(min(p[0], p[2]), min(p[4], p[6])), min(min(p[1], p[3]), min(p[5], p[7])) - 2f * density, debugText)
        }
        info?.let { t ->
            var y = 150f * density
            for (row in t.split('\n')) { canvas.drawText(row, 12f * density, y, infoPaint); y += 14f * density }
        }
        for (q in matches) {
            val p = mapQuad(q)
            drawPath(canvas, p, halo, 6f * density)
            drawPath(canvas, p, stroke, 6f * density)
        }
    }

    private fun drawTiles(canvas: Canvas) {
        val s = currentScale()
        // largest power-of-two sample that still gives >= 1 bitmap px per screen px; tiles are only worth it below the overview's sample
        var sample = 1
        while (sample * 2 * s <= 1f) sample *= 2
        if (sample >= baseSample) return
        val inv = Matrix()
        if (!m.invert(inv)) return
        val vis = RectF(0f, 0f, width.toFloat(), height.toFloat())
        inv.mapRect(vis)
        val span = TILE * sample
        val tx0 = max(0, (vis.left / span).toInt()); val tx1 = min((fullW - 1) / span, (vis.right / span).toInt())
        val ty0 = max(0, (vis.top / span).toInt()); val ty1 = min((fullH - 1) / span, (vis.bottom / span).toInt())
        for (ty in ty0..ty1) for (tx in tx0..tx1) {
            val key = Key(sample, tx, ty)
            val bmp = cache.get(key)
            if (bmp != null) {
                canvas.save()
                canvas.concat(m)
                canvas.translate((tx * span).toFloat(), (ty * span).toFloat())
                canvas.scale(sample.toFloat(), sample.toFloat())
                canvas.drawBitmap(bmp, 0f, 0f, bmpPaint)
                canvas.restore()
            } else request(key, span)
        }
    }

    private fun request(key: Key, span: Int) {
        if (!pending.add(key)) return
        val gen = generation
        val p = photo ?: return
        try {
            loader.execute {
                val bmp = decodeTile(p, key, span, gen)
                post {
                    pending.remove(key)
                    if (bmp != null && gen == generation) { cache.put(key, bmp); invalidate() }
                }
            }
        } catch (e: Exception) { pending.remove(key) }
    }

    private fun decodeTile(p: PhotoFile, key: Key, span: Int, gen: Int): Bitmap? {
        if (gen != generation) return null
        val x = key.tx * span; val y = key.ty * span
        val rect = IRect(x, y, min(span, fullW - x), min(span, fullH - y))
        val rr = TileGrid.uprightRectToRaw(rect, p.rawW, p.rawH, p.rotation)
        val o = BitmapFactory.Options().apply { inSampleSize = key.sample }
        val raw = synchronized(this) {
            if (gen != generation) return null
            try { decoder?.decodeRegion(Rect(rr.x, rr.y, rr.right, rr.bottom), o) } catch (e: Exception) { null }
        } ?: return null
        return ScanRunner.rotate(raw, ScanRunner.rotationMatrix(p.rotation))
    }

    private fun mapQuad(q: Quad): FloatArray {
        q.points.forEachIndexed { i, p -> pts[i * 2] = p.x; pts[i * 2 + 1] = p.y }
        m.mapPoints(pts)
        return pts.copyOf()
    }

    /** Draws the quad grown by [pad] px; tiny boxes are grown to a minimum size so they stay findable when zoomed out. */
    private fun drawPath(canvas: Canvas, p: FloatArray, paint: Paint, pad: Float) {
        val cx = (p[0] + p[2] + p[4] + p[6]) / 4f
        val cy = (p[1] + p[3] + p[5] + p[7]) / 4f
        val minHalf = if (pad > 0f) 14f * density else 0f
        val w = (max(max(p[0], p[2]), max(p[4], p[6])) - min(min(p[0], p[2]), min(p[4], p[6]))) / 2f
        val h = (max(max(p[1], p[3]), max(p[5], p[7])) - min(min(p[1], p[3]), min(p[5], p[7]))) / 2f
        val gx = max(0f, minHalf - w)
        val gy = max(0f, minHalf - h)
        path.reset()
        for (i in 0 until 4) {
            val x = p[i * 2]; val y = p[i * 2 + 1]
            val nx = x + (if (x >= cx) pad + gx else -(pad + gx))
            val ny = y + (if (y >= cy) pad + gy else -(pad + gy))
            if (i == 0) path.moveTo(nx, ny) else path.lineTo(nx, ny)
        }
        path.close()
        canvas.drawPath(path, paint)
    }

    private companion object { const val TILE = 512 }
}
