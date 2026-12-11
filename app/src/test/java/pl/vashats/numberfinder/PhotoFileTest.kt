package pl.vashats.numberfinder

import org.junit.Assert.*
import org.junit.Test

/** The photo-file path: EXIF rotation, scan passes, and region-decode + rotate tiling, checked on real pixel arrays. */
class PhotoFileTest {

    // ---- EXIF ----

    @Test fun exifOrientationToRotation() {
        assertEquals(0, ExifRotation.fromOrientation(1))
        assertEquals(0, ExifRotation.fromOrientation(2))
        assertEquals(180, ExifRotation.fromOrientation(3))
        assertEquals(180, ExifRotation.fromOrientation(4))
        assertEquals(90, ExifRotation.fromOrientation(6))     // the usual portrait photo
        assertEquals(270, ExifRotation.fromOrientation(8))
        assertEquals(0, ExifRotation.fromOrientation(0))      // undefined
    }

    // ---- scan passes ----

    @Test fun passesFor12MpPhoto() {
        val st = StagePlan.stages(3000, 4000)              // portrait 12 MP (upright)
        assertEquals(listOf(Stage.COARSE, Stage.DEEP), st.map { it.stage })
        assertEquals(1, st[0].sample)
        assertTrue(st[0].overview)
        assertEquals(2, st[1].upscale)
        assertEquals(768, st[1].tileFull)
        // 12 detail tiles in the coarse pass, 7x5=35 in the deep one
        assertEquals(12, TileGrid.tiles(3000, 4000, st[0].tileFull, st[0].overlapFull).size)
        assertEquals(35, TileGrid.tiles(3000, 4000, st[1].tileFull, st[1].overlapFull).size)
    }

    @Test fun hugePhotosGetAFullResolutionPass() {
        val st = StagePlan.stages(6120, 8160)             // 50 MP
        assertEquals(listOf(Stage.COARSE, Stage.FULL), st.map { it.stage })   // never thrown away: FULL is at sample 1
        assertEquals(2, st[0].sample)
        assertEquals(1, st[1].sample)
        assertEquals(1280, st[1].tileFull)
        assertTrue(TileGrid.tiles(6120, 8160, 1280, 256).size <= 60)
    }

    @Test fun freshScanSkipsDeepWithoutAQuery() {
        assertEquals(listOf(Stage.COARSE), StagePlan.fresh(3000, 4000, false).map { it.stage })
        assertEquals(listOf(Stage.COARSE, Stage.DEEP), StagePlan.fresh(3000, 4000, true).map { it.stage })
    }

    // ---- tile scaling back to the full picture (sample and upscale) ----

    @Test fun tileLinesMapBackForSampledAndUpscaledTiles() {
        // coarse tile of a 50 MP photo: 2560 full px decoded at 1/2 -> 1280 bitmap px; a char at bitmap x=100..110
        val tile = IRect(2000, 3000, 2560, 2560)
        val line = OcrLine(listOf(OcrChar('6', Quad.ofRect(100f, 40f, 110f, 60f))))
        val back = ScanMerger.transformLines(listOf(line), tile.w / 1280f, tile.h / 1280f, tile.x.toFloat(), tile.y.toFloat())
        assertEquals(2000f + 200f, back[0].chars[0].box!!.minX, 1e-3f)
        assertEquals(3000f + 80f, back[0].chars[0].box!!.minY, 1e-3f)
        // deep tile: 640 full px upscaled 2x -> 1280 bitmap px
        val deep = IRect(640, 480, 640, 640)
        val l2 = OcrLine(listOf(OcrChar('6', Quad.ofRect(100f, 40f, 120f, 80f))))
        val b2 = ScanMerger.transformLines(listOf(l2), deep.w / 1280f, deep.h / 1280f, deep.x.toFloat(), deep.y.toFloat())
        assertEquals(640f + 50f, b2[0].chars[0].box!!.minX, 1e-3f)
        assertEquals(480f + 40f, b2[0].chars[0].box!!.maxY, 1e-3f)
    }

    // ---- pixel-exact: crop of the upright picture == rotated crop of the raw file region ----

    private class Img(val w: Int, val h: Int, val px: IntArray) {
        fun at(x: Int, y: Int) = px[y * w + x]
        fun crop(r: IRect) = Img(r.w, r.h, IntArray(r.w * r.h) { i -> at(r.x + i % r.w, r.y + i / r.w) })
        /** Rotate clockwise by [deg] (what Matrix.postRotate / ImageInfo.rotationDegrees mean). */
        fun rotateCw(deg: Int): Img = when (((deg % 360) + 360) % 360) {
            90 -> Img(h, w, IntArray(w * h)).also { o -> for (y in 0 until h) for (x in 0 until w) o.px[x * h + (h - 1 - y)] = at(x, y) }
            180 -> Img(w, h, IntArray(w * h)).also { o -> for (y in 0 until h) for (x in 0 until w) o.px[(h - 1 - y) * w + (w - 1 - x)] = at(x, y) }
            270 -> Img(h, w, IntArray(w * h)).also { o -> for (y in 0 until h) for (x in 0 until w) o.px[(w - 1 - x) * h + y] = at(x, y) }
            else -> this
        }
        fun same(o: Img) = w == o.w && h == o.h && px.contentEquals(o.px)
    }

    private fun raw(w: Int, h: Int) = Img(w, h, IntArray(w * h) { i -> (i % w) * 10_000 + (i / w) })   // unique per pixel

    @Test fun tilesFromRawFileMatchTheUprightPicture() {
        val rw = 400; val rh = 300        // small stand-in for a 4000x3000 JPEG
        val rawImg = raw(rw, rh)
        for (rot in listOf(0, 90, 180, 270)) {
            val upright = rawImg.rotateCw(rot)
            val (uw, uh) = ViewTransform.uprightSize(rw, rh, rot)
            assertEquals(uw, upright.w); assertEquals(uh, upright.h)
            val tiles = TileGrid.tiles(uw, uh, 128, 26)       // same shape of grid as 1280/256, scaled down
            assertTrue(tiles.size > 4)
            for (t in tiles) {
                val rr = TileGrid.uprightRectToRaw(t, rw, rh, rot)
                assertTrue("raw rect in bounds rot=$rot $rr", rr.x >= 0 && rr.y >= 0 && rr.right <= rw && rr.bottom <= rh)
                val viaFile = rawImg.crop(rr).rotateCw(rot)     // what ScanRunner does: decodeRegion(raw rect) then rotate
                assertTrue("tile $t rot=$rot", viaFile.same(upright.crop(t)))
            }
        }
    }

    @Test fun matchInRotatedTileLandsOnTheRightGlobalPixel() {
        // a "digit" at raw pixel (320, 40); photo has EXIF rotation 90, so upright x = rawH-1-40, y = 320
        val rw = 400; val rh = 300; val rot = 90
        val (uw, uh) = ViewTransform.uprightSize(rw, rh, rot)
        val upX = rh - 1 - 40; val upY = 320
        val t = TileGrid.tiles(uw, uh, 128, 26).first { upX >= it.x && upX < it.right && upY >= it.y && upY < it.bottom }
        val rr = TileGrid.uprightRectToRaw(t, rw, rh, rot)
        assertTrue(320 >= rr.x && 320 < rr.right && 40 >= rr.y && 40 < rr.bottom)    // the tile's raw region contains that pixel
        // in the rotated tile bitmap the pixel sits at (upX - t.x, upY - t.y); mapping back adds the tile origin
        val back = ScanMerger.transformLines(
            listOf(OcrLine(listOf(OcrChar('6', Quad.ofRect((upX - t.x).toFloat(), (upY - t.y).toFloat(), (upX - t.x + 1).toFloat(), (upY - t.y + 1).toFloat()))))),
            1f, 1f, t.x.toFloat(), t.y.toFloat())
        assertEquals(upX.toFloat(), back[0].chars[0].box!!.minX, 1e-3f)
        assertEquals(upY.toFloat(), back[0].chars[0].box!!.minY, 1e-3f)
    }
}
