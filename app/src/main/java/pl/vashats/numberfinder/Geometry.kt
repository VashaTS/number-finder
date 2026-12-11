package pl.vashats.numberfinder

import kotlin.math.max
import kotlin.math.min

/** Plain geometry types (no android.graphics) so the logic can be unit-tested on the JVM. */
data class Pt(val x: Float, val y: Float)

/** A quadrilateral in clockwise order: top-left, top-right, bottom-right, bottom-left of the *text*. */
data class Quad(val tl: Pt, val tr: Pt, val br: Pt, val bl: Pt) {
    val points: List<Pt> get() = listOf(tl, tr, br, bl)

    fun map(f: (Pt) -> Pt) = Quad(f(tl), f(tr), f(br), f(bl))

    val minX get() = points.minOf { it.x }
    val maxX get() = points.maxOf { it.x }
    val minY get() = points.minOf { it.y }
    val maxY get() = points.maxOf { it.y }

    companion object {
        fun ofRect(left: Float, top: Float, right: Float, bottom: Float) =
            Quad(Pt(left, top), Pt(right, top), Pt(right, bottom), Pt(left, bottom))
    }
}

/**
 * Maps coordinates of an *upright* analysis image (what ML Kit reports after it has applied the
 * rotation we pass in) onto a preview view that shows the same camera frame with
 * PreviewView.ScaleType.FILL_CENTER (scale to cover, centre, crop the overflow).
 */
class ViewTransform(
    val imageWidth: Int,
    val imageHeight: Int,
    val viewWidth: Float,
    val viewHeight: Float,
) {
    val scale: Float = max(viewWidth / imageWidth, viewHeight / imageHeight)
    val offsetX: Float = (viewWidth - imageWidth * scale) / 2f
    val offsetY: Float = (viewHeight - imageHeight * scale) / 2f

    fun map(p: Pt) = Pt(p.x * scale + offsetX, p.y * scale + offsetY)
    fun map(q: Quad) = q.map { map(it) }

    companion object {
        /** Size of the image after rotating by [rotationDegrees] (0/90/180/270) clockwise. */
        fun uprightSize(bufferWidth: Int, bufferHeight: Int, rotationDegrees: Int): Pair<Int, Int> =
            if (((rotationDegrees % 360) + 360) % 360 % 180 == 90) bufferHeight to bufferWidth
            else bufferWidth to bufferHeight

        /** Is [q] at least partly inside a view of the given size? */
        fun isVisible(q: Quad, viewWidth: Float, viewHeight: Float): Boolean =
            q.maxX > 0f && q.maxY > 0f && q.minX < viewWidth && q.minY < viewHeight

        fun clamp(v: Float, lo: Float, hi: Float) = max(lo, min(hi, v))
    }
}
