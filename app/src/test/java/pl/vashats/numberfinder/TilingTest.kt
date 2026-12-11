package pl.vashats.numberfinder

import org.junit.Assert.*
import org.junit.Test

class TilingTest {

    @Test fun axisSingleTileWhenSmall() {
        assertEquals(listOf(0 to 1000), TileGrid.axis(1000, 1280, 256))
        assertEquals(listOf(0 to 1280), TileGrid.axis(1280, 1280, 256))
    }

    @Test fun axisCoversAndOverlaps() {
        for (total in listOf(1281, 2000, 3000, 4000, 4608, 6000, 9000)) {
            val a = TileGrid.axis(total, 1280, 256)
            assertEquals(0, a.first().first)
            assertEquals(total, a.last().first + a.last().second)       // ends exactly at the edge
            for (i in 1 until a.size) {
                val overlap = (a[i - 1].first + a[i - 1].second) - a[i].first
                assertTrue("total=$total overlap=$overlap", overlap >= 256)   // never less than requested
                assertTrue(a[i].first > a[i - 1].first)                       // always progresses
            }
            assertTrue(a.all { it.second == 1280 })
        }
    }

    @Test fun gridFor12MpPhoto() {
        val t = TileGrid.tiles(4000, 3000, 1280, 256)
        assertEquals(4 * 3, t.size)
        assertTrue(t.all { it.x >= 0 && it.y >= 0 && it.right <= 4000 && it.bottom <= 3000 })
        // every pixel is covered
        for (x in listOf(0, 1279, 1280, 2000, 3999)) for (y in listOf(0, 1279, 1500, 2999))
            assertTrue("($x,$y)", t.any { x >= it.x && x < it.right && y >= it.y && y < it.bottom })
    }

    @Test fun smallImageIsOneTile() = assertEquals(listOf(IRect(0, 0, 800, 600)), TileGrid.tiles(800, 600, 1280, 256))

    @Test fun sampleBoundsTileCount() {
        assertEquals(1, TileGrid.sampleFor(4000, 4608))
        assertEquals(2, TileGrid.sampleFor(8000, 4608))
        assertEquals(4, TileGrid.sampleFor(16000, 4608))
        val s = TileGrid.sampleFor(8000, 4608)
        assertEquals(4 * 3, TileGrid.tiles(8000, 6000, 1280 * s, 256 * s).size)   // 50 MP phone: still 12 detail tiles
    }

    @Test fun uprightRectToRawMatchesRotation() {
        // Independent check: rotate the raw rect's corners to upright with BufferToView and compare.
        val rawW = 4000; val rawH = 3000
        for (rot in listOf(0, 90, 180, 270)) {
            val (uw, uh) = ViewTransform.uprightSize(rawW, rawH, rot)
            val up = IRect(700, 200, 1280, 900)
            val raw = TileGrid.uprightRectToRaw(up, rawW, rawH, rot)
            assertTrue(raw.x >= 0 && raw.y >= 0 && raw.right <= rawW && raw.bottom <= rawH)
            val conv = BufferToView(rawW, rawH, rot, uw.toFloat(), uh.toFloat())   // view == upright image => identity scale
            val q = conv.map(Quad.ofRect(raw.x.toFloat(), raw.y.toFloat(), raw.right.toFloat(), raw.bottom.toFloat()))
            assertEquals("rot=$rot", up.x.toFloat(), q.minX, 0.01f)
            assertEquals("rot=$rot", up.y.toFloat(), q.minY, 0.01f)
            assertEquals("rot=$rot", up.right.toFloat(), q.maxX, 0.01f)
            assertEquals("rot=$rot", up.bottom.toFloat(), q.maxY, 0.01f)
        }
    }

    // ---- merge ----

    private fun line(text: String, x: Float, y: Float, w: Float = 10f) = OcrLine(text.mapIndexed { i, c ->
        OcrChar(c, Quad.ofRect(x + i * w, y, x + (i + 1) * w, y + 20f))
    })

    @Test fun transformLinesScalesAndOffsets() {
        val out = ScanMerger.transformLines(listOf(line("64", 10f, 5f)), 2f, 2f, 1000f, 500f)
        assertEquals(1020f, out[0].chars[0].box!!.minX, 1e-3f)
        assertEquals(510f, out[0].chars[0].box!!.minY, 1e-3f)
        assertEquals(1060f, out[0].chars[1].box!!.maxX, 1e-3f)
    }

    @Test fun matchInOverlapIsReportedOnce() {
        // two neighbouring tiles overlap on x 1024..1280; "6461" sits at x 1100..1140 fully inside both
        val t1 = IRect(0, 0, 1280, 1280); val t2 = IRect(1024, 0, 1280, 1280)
        val r = listOf(TileResult(t1, listOf(line("6461", 1100f, 300f))), TileResult(t2, listOf(line("6461", 1100.5f, 300.5f))))
        val m = ScanMerger.merge(r, "6461", 2304, 1280)
        assertEquals(1, m.matches.size)
        assertEquals(1, m.lines.size)
    }

    @Test fun twoRealLabelsStayTwo() {
        val t = IRect(0, 0, 1280, 1280)
        val r = listOf(TileResult(t, listOf(line("6463", 100f, 100f), line("6463", 600f, 900f))))
        assertEquals(2, ScanMerger.merge(r, "6463", 1280, 1280).matches.size)
    }

    @Test fun matchCutByInteriorEdgeIsDropped() {
        // tile 1 ends at x=1280; the text "64915" is cut after "6491": must NOT count as whole 6491
        val t1 = IRect(0, 0, 1280, 1280)
        val cut = TileResult(t1, listOf(line("6491", 1240f, 100f)))     // 1240..1280 touches the cut edge
        assertEquals(0, ScanMerger.merge(listOf(cut), "6491", 2304, 1280).matches.size)
        // ...but the same box at the right border of the *image* is fine
        assertEquals(1, ScanMerger.merge(listOf(cut), "6491", 1280, 1280).matches.size)
        // and the full text is seen whole by the next tile, where it correctly does not match as 6491
        val t2 = IRect(1024, 0, 1280, 1280)
        val whole = TileResult(t2, listOf(line("64915", 1240f, 100f)))
        assertEquals(0, ScanMerger.merge(listOf(cut, whole), "6491", 2304, 1280).matches.size)
    }

    @Test fun exactReadingBeatsFuzzyDuplicate() {
        val t = IRect(0, 0, 1280, 1280)
        val r = listOf(
            TileResult(t, listOf(line("646l", 100f, 100f))),
            TileResult(IRect(0, 0, 1280, 1280), listOf(line("6461", 100f, 100f))),
        )
        val m = ScanMerger.merge(r, "6461", 1280, 1280).matches
        assertEquals(1, m.size)
        assertFalse(m[0].fuzzy)
    }

    @Test fun overviewAndTileAgreeOnBigText() {
        val overview = TileResult(IRect(0, 0, 4000, 3000), listOf(line("6461", 1500f, 1200f, w = 80f)))
        val tile = TileResult(IRect(1024, 1024, 1280, 1280), listOf(line("646", 1500f, 1200f, w = 80f)))   // big text cut: no match here
        val m = ScanMerger.merge(listOf(overview, tile), "6461", 4000, 3000)
        assertEquals(1, m.matches.size)
    }

    @Test fun overlapRatio() {
        val a = Quad.ofRect(0f, 0f, 10f, 10f)
        assertEquals(1f, ScanMerger.overlapRatio(a, a), 1e-4f)
        assertEquals(0f, ScanMerger.overlapRatio(a, Quad.ofRect(20f, 20f, 30f, 30f)), 1e-4f)
        assertEquals(0.5f, ScanMerger.overlapRatio(a, Quad.ofRect(5f, 0f, 15f, 10f)), 1e-4f)
    }
}
