package pl.vashats.numberfinder

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View

/** Draws a red outline for every match, in view coordinates. */
class OverlayView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private var quads: List<Quad> = emptyList()
    private val density = resources.displayMetrics.density
    private val pad = 3f * density

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.RED
        strokeWidth = 3f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val halo = Paint(stroke).apply {
        color = Color.WHITE
        strokeWidth = 5.5f * density
    }
    private val path = Path()

    /** Quads must already be in view coordinates. */
    fun setQuads(q: List<Quad>) {
        quads = q
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        for (q in quads) {
            val cx = (q.tl.x + q.tr.x + q.br.x + q.bl.x) / 4f
            val cy = (q.tl.y + q.tr.y + q.br.y + q.bl.y) / 4f
            path.reset()
            q.points.forEachIndexed { i, p ->
                val x = grow(p.x, cx)
                val y = grow(p.y, cy)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            canvas.drawPath(path, halo)
            canvas.drawPath(path, stroke)
        }
    }

    private fun grow(v: Float, c: Float) = if (v >= c) v + pad else v - pad
}
