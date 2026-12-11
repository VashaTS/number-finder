package pl.vashats.numberfinder

import android.graphics.Point
import android.graphics.Rect
import com.google.mlkit.vision.text.Text

/** Converts ML Kit results to the plain [OcrLine]s used by [DigitMatcher]. */
object MlKitAdapter {

    fun toLines(text: Text): List<OcrLine> {
        val lines = ArrayList<OcrLine>()
        for (block in text.textBlocks) for (line in block.lines) {
            val chars = ArrayList<OcrChar>()
            for (element in line.elements) {
                if (chars.isNotEmpty()) chars.add(OcrChar(' ', null))
                val symbols = element.symbols
                if (symbols.isNotEmpty()) {
                    for (sym in symbols) {
                        val box = quadOf(sym.cornerPoints, sym.boundingBox) ?: continue
                        val t = sym.text
                        if (t.length <= 1) {
                            if (t.isNotEmpty()) chars.add(OcrChar(t[0], box))
                        } else {
                            // Rare multi-character symbol: split its box evenly.
                            for ((i, c) in t.withIndex()) chars.add(OcrChar(c, slice(box, i, t.length)))
                        }
                    }
                } else {
                    // No symbol info: spread the element's characters evenly across its box.
                    val box = quadOf(element.cornerPoints, element.boundingBox) ?: continue
                    val t = element.text
                    for ((i, c) in t.withIndex()) chars.add(OcrChar(c, slice(box, i, t.length)))
                }
            }
            if (chars.isNotEmpty()) lines.add(OcrLine(chars))
        }
        return lines
    }

    private fun quadOf(corners: Array<Point>?, rect: Rect?): Quad? {
        if (corners != null && corners.size == 4) {
            return Quad(
                Pt(corners[0].x.toFloat(), corners[0].y.toFloat()),
                Pt(corners[1].x.toFloat(), corners[1].y.toFloat()),
                Pt(corners[2].x.toFloat(), corners[2].y.toFloat()),
                Pt(corners[3].x.toFloat(), corners[3].y.toFloat()),
            )
        }
        if (rect != null) return Quad.ofRect(rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat())
        return null
    }

    /** The [index]-th of [count] equal slices of [q], along its top/bottom edges. */
    internal fun slice(q: Quad, index: Int, count: Int): Quad {
        fun lerp(a: Pt, b: Pt, t: Float) = Pt(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
        val t0 = index.toFloat() / count
        val t1 = (index + 1f) / count
        return Quad(lerp(q.tl, q.tr, t0), lerp(q.tl, q.tr, t1), lerp(q.bl, q.br, t1), lerp(q.bl, q.br, t0))
    }
}
