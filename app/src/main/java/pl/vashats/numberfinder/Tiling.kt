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

/** Scan passes, cheapest first. A later pass only runs when the earlier ones found nothing (or the user asks for more). */
enum class Stage { COARSE, FULL, DEEP }

/**
 * One pass: tiles of [tileFull] x [tileFull] full-resolution pixels, decoded at 1/[sample], then scaled by [upscale]
 * before OCR. COARSE also OCRs a downscaled overview of the whole picture.
 */
data class StageSpec(
    val stage: Stage,
    val sample: Int,
    val tileFull: Int,
    val overlapFull: Int,
    val upscale: Int,
    val overview: Boolean,
)

object StagePlan {
    const val BITMAP_TILE = 1280        // pixels handed to ML Kit per tile edge
    const val BITMAP_OVERLAP = 256
    const val MAX_COARSE_LONG_SIDE = 4608
    const val DEEP_MAX_LONG_SIDE = 5000 // 2x upscaling a 50 MP picture would mean >100 tiles
    const val DEEP_TILE = 768
    const val DEEP_OVERLAP = 160

    fun stages(uprightW: Int, uprightH: Int): List<StageSpec> {
        val long = maxOf(uprightW, uprightH)
        val s0 = TileGrid.sampleFor(long, MAX_COARSE_LONG_SIDE)
        val out = ArrayList<StageSpec>()
        out.add(StageSpec(Stage.COARSE, s0, BITMAP_TILE * s0, BITMAP_OVERLAP * s0, 1, overview = true))
        // The picture is bigger than the coarse pass can see: a second pass at full resolution, so nothing is ever thrown away.
        if (s0 > 1) out.add(StageSpec(Stage.FULL, 1, BITMAP_TILE, BITMAP_OVERLAP, 1, overview = false))
        // Tiny text: 2x upscaled half-size tiles.
        if (long <= DEEP_MAX_LONG_SIDE) out.add(StageSpec(Stage.DEEP, 1, DEEP_TILE, DEEP_OVERLAP, 2, overview = false))
        return out
    }

    /** What to run for a fresh scan: everything up to a found match, but DEEP only when there is a number to look for. */
    fun fresh(uprightW: Int, uprightH: Int, haveQuery: Boolean): List<StageSpec> =
        stages(uprightW, uprightH).filter { haveQuery || it.stage != Stage.DEEP }
}

/** EXIF orientation tag -> clockwise rotation that makes the stored pixels upright (mirroring is ignored). */
object ExifRotation {
    fun fromOrientation(orientation: Int): Int = when (orientation) {
        3, 4 -> 180
        6, 5 -> 90
        8, 7 -> 270
        else -> 0
    }
}
