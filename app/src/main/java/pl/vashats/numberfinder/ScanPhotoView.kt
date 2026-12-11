package pl.vashats.numberfinder

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Frozen photo with pinch-zoom, pan and double-tap, plus red match boxes (and optional yellow debug lines).
 * Box coordinates are in the full upright picture; the shown bitmap may be a downscaled copy of it.
 */
class ScanPhotoView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private var bitmap: Bitmap? = null
    private var k = 1f                          // bitmap pixels per full-picture pixel
    private val m = Matrix()                    // bitmap -> view
    private var fit = 1f
    private var matches: List<Quad> = emptyList()
    private var debugLines: List<Pair<Quad, String>> = emptyList()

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

    fun setPhoto(bmp: Bitmap?, fullWidth: Int) {
        bitmap = bmp
        k = if (bmp == null || fullWidth == 0) 1f else bmp.width.toFloat() / fullWidth
        resetView()
    }

    fun setMatches(q: List<Quad>) { matches = q; invalidate() }
    fun setDebugLines(l: List<Pair<Quad, String>>) { debugLines = l; invalidate() }

    private fun resetView() {
        val b = bitmap
        m.reset()
        if (b != null && width > 0 && height > 0) {
            fit = min(width.toFloat() / b.width, height.toFloat() / b.height)
            m.postScale(fit, fit)
            m.postTranslate((width - b.width * fit) / 2f, (height - b.height * fit) / 2f)
        }
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); resetView() }

    private fun currentScale(): Float { val v = FloatArray(9); m.getValues(v); return v[Matrix.MSCALE_X] }

    private fun constrain() {
        val b = bitmap ?: return
        val v = FloatArray(9); m.getValues(v)
        val s = v[Matrix.MSCALE_X]
        val w = b.width * s; val h = b.height * s
        var tx = v[Matrix.MTRANS_X]; var ty = v[Matrix.MTRANS_Y]
        tx = if (w <= width) (width - w) / 2f else tx.coerceIn(width - w, 0f)
        ty = if (h <= height) (height - h) / 2f else ty.coerceIn(height - h, 0f)
        v[Matrix.MTRANS_X] = tx; v[Matrix.MTRANS_Y] = ty
        m.setValues(v)
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val target = (currentScale() * d.scaleFactor).coerceIn(fit, fit * 12f)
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
            else { val f = (fit * 4f) / s; m.postScale(f, f, e.x, e.y); constrain(); invalidate() }
            return true
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(e)
        gestures.onTouchEvent(e)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap ?: return
        canvas.drawBitmap(b, m, bmpPaint)
        for ((q, text) in debugLines) {
            val p = mapQuad(q) ?: continue
            drawPath(canvas, p, debugStroke, 0f)
            canvas.drawText(text, min(min(p[0], p[2]), min(p[4], p[6])), min(min(p[1], p[3]), min(p[5], p[7])) - 2f * density, debugText)
        }
        for (q in matches) {
            val p = mapQuad(q) ?: continue
            drawPath(canvas, p, halo, 6f * density)
            drawPath(canvas, p, stroke, 6f * density)
        }
    }

    private fun mapQuad(q: Quad): FloatArray? {
        q.points.forEachIndexed { i, p -> pts[i * 2] = p.x * k; pts[i * 2 + 1] = p.y * k }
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
        val gx = max(0f, minHalf - w)   // extra growth so the smaller side reaches the minimum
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
}
