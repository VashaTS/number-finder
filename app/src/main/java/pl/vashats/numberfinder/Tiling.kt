package pl.vashats.numberfinder

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

data class IRect(val x: Int, val y: Int, val w: Int, val h: Int) {
    val right get() = x + w
    val bottom get() = y + h
}

/** Splits a big picture into overlapping tiles so small text stays at a size the OCR handles well. */
object TileGrid {

    /** (start, length) pairs covering [0, total) with tiles of at most [tile] and at least [overlap] shared between neighbours. */
    fun axis(total: Int, tile: Int, overlap: Int): List<Pair<Int, Int>> {
        require(tile > overlap && overlap >= 0)
        if (total <= tile) return listOf(0 to total)
        val step = tile - overlap
        val n = ceil((total - tile).toDouble() / step).toInt() + 1
        // spread evenly so the last tile ends exactly at [total] and every overlap is >= [overlap]
        return (0 until n).map { i -> (((total - tile).toLong() * i) / (n - 1)).toInt() to tile }
    }

    fun tiles(width: Int, height: Int, tile: Int, overlap: Int): List<IRect> {
        val xs = axis(width, tile, overlap)
        val ys = axis(height, tile, overlap)
        return ys.flatMap { (y, h) -> xs.map { (x, w) -> IRect(x, y, min(w, width), min(h, height)) } }
    }

    /** Smallest power of two so that the longer side, divided by it, is at most [maxLongSide]. */
    fun sampleFor(longSide: Int, maxLongSide: Int): Int {
        var s = 1
        while (longSide / s > maxLongSide) s *= 2
        return s
    }

    /**
     * Maps a rectangle of the *upright* picture to the same area of the *raw* (unrotated) JPEG buffer.
     * [rotation] is the clockwise rotation that makes the raw buffer upright (ImageInfo.rotationDegrees).
     */
    fun uprightRectToRaw(r: IRect, rawW: Int, rawH: Int, rotation: Int): IRect = when (((rotation % 360) + 360) % 360) {
        90 -> IRect(r.y, rawH - r.right, r.h, r.w)
        180 -> IRect(rawW - r.right, rawH - r.bottom, r.w, r.h)
        270 -> IRect(rawW - r.bottom, r.x, r.h, r.w)
        else -> r
    }
}

/** One OCR pass over a tile; [lines] are already in full-upright-picture pixel coordinates. */
data class TileResult(val tile: IRect, val lines: List<OcrLine>)

data class MergedScan(val matches: List<Match>, val lines: List<OcrLine>)

object ScanMerger {

    /** Text hugging a cut edge of a tile may be truncated (e.g. "64915" cut to "6491"), so such matches are ignored. */
    const val CUT_MARGIN = 6f

    fun transformLines(lines: List<OcrLine>, sx: Float, sy: Float, ox: Float, oy: Float): List<OcrLine> =
        lines.map { l ->
            OcrLine(l.chars.map { c ->
                OcrChar(c.ch, c.box?.map { p -> Pt(p.x * sx + ox, p.y * sy + oy) })
            })
        }

    fun touchesCutEdge(box: Quad, tile: IRect, imageW: Int, imageH: Int, margin: Float = CUT_MARGIN): Boolean =
        (tile.x > 0 && box.minX < tile.x + margin) ||
            (tile.y > 0 && box.minY < tile.y + margin) ||
            (tile.right < imageW && box.maxX > tile.right - margin) ||
            (tile.bottom < imageH && box.maxY > tile.bottom - margin)

    /** Intersection area over the smaller of the two areas, on axis-aligned bounds. */
    fun overlapRatio(a: Quad, b: Quad): Float {
        val iw = min(a.maxX, b.maxX) - max(a.minX, b.minX)
        val ih = min(a.maxY, b.maxY) - max(a.minY, b.minY)
        if (iw <= 0f || ih <= 0f) return 0f
        val areaA = (a.maxX - a.minX) * (a.maxY - a.minY)
        val areaB = (b.maxX - b.minX) * (b.maxY - b.minY)
        val m = min(areaA, areaB)
        return if (m <= 0f) 0f else iw * ih / m
    }

    /** Keeps one match per physical spot; an exact (non-fuzzy) reading wins over a look-alike one. */
    fun dedupeMatches(all: List<Match>, minOverlap: Float = 0.5f): List<Match> {
        val out = ArrayList<Match>()
        for (m in all) {
            val i = out.indexOfFirst { overlapRatio(it.box, m.box) >= minOverlap }
            if (i < 0) out.add(m) else if (out[i].fuzzy && !m.fuzzy) out[i] = m
        }
        return out
    }

    fun dedupeLines(all: List<OcrLine>): List<OcrLine> {
        val out = ArrayList<OcrLine>()
        for (l in all) {
            val q = l.quad ?: continue
            val dup = out.any { o -> o.text == l.text && o.quad?.let { overlapRatio(it, q) >= 0.5f } == true }
            if (!dup) out.add(l)
        }
        return out
    }

    fun merge(results: List<TileResult>, query: String, imageW: Int, imageH: Int, allowFuzzy: Boolean = true): MergedScan {
        val matches = ArrayList<Match>()
        val lines = ArrayList<OcrLine>()
        for (r in results) {
            for (m in DigitMatcher.find(r.lines, query, allowFuzzy)) {
                if (!touchesCutEdge(m.box, r.tile, imageW, imageH)) matches.add(m)
            }
            for (l in r.lines) {
                val q = l.quad ?: continue
                if (!touchesCutEdge(q, r.tile, imageW, imageH)) lines.add(l)
            }
        }
        return MergedScan(dedupeMatches(matches), dedupeLines(lines))
    }
}
