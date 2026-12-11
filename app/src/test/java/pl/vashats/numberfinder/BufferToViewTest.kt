package pl.vashats.numberfinder

import org.junit.Assert.*
import org.junit.Test

/**
 * Simulates a portrait phone. The camera sensor is landscape (buffer 1920x1440, wider than tall) and
 * ImageInfo.rotationDegrees is 90 (back camera, sensor mounted 90 degrees) or 270. ML Kit reports boxes in the
 * unrotated buffer space. The tests start from a rectangle in the *upright* picture, build the buffer rectangle
 * independently (inverse rotation written out by hand), and check that the forward mapping returns the expected
 * preview rectangle, with wide boxes staying wide.
 */
class BufferToViewTest {

    private val bw = 1920
    private val bh = 1440
    // preview: tall phone screen, FILL_CENTER crops the sides of the upright 1440x1920 picture
    private val vw = 1080f
    private val vh = 2340f

    /** Upright rect -> buffer rect for rotation 90 (clockwise): buffer x = v, buffer y = bh - u. */
    private fun bufferRect90(l: Float, t: Float, r: Float, b: Float) = Quad.ofRect(t, bh - r, b, bh - l)

    /** Upright rect -> buffer rect for rotation 270: buffer x = bw - v, buffer y = u. */
    private fun bufferRect270(l: Float, t: Float, r: Float, b: Float) = Quad.ofRect(bw - b, l, bw - t, r)

    /** Where an upright rect should land in the view (FILL_CENTER by hand). */
    private fun expectedView(l: Float, t: Float, r: Float, b: Float): FloatArray {
        val s = maxOf(vw / 1440f, vh / 1920f)
        val ox = (vw - 1440f * s) / 2f
        val oy = (vh - 1920f * s) / 2f
        return floatArrayOf(l * s + ox, t * s + oy, r * s + ox, b * s + oy)
    }

    private fun assertRect(exp: FloatArray, q: Quad, tol: Float = 0.5f) {
        assertEquals(exp[0], q.minX, tol); assertEquals(exp[1], q.minY, tol)
        assertEquals(exp[2], q.maxX, tol); assertEquals(exp[3], q.maxY, tol)
    }

    @Test fun rotation90_wideStaysWide() {
        // a "6491" label: 220 wide, 80 tall in the upright picture
        val (l, t, r, b) = listOf(600f, 900f, 820f, 980f)
        val m = BufferToView(bw, bh, 90, vw, vh)
        val out = m.map(bufferRect90(l, t, r, b))
        assertRect(expectedView(l, t, r, b), out)
        assertTrue("must stay wide", out.maxX - out.minX > 2 * (out.maxY - out.minY))
    }

    @Test fun rotation270_wideStaysWide() {
        val (l, t, r, b) = listOf(300f, 400f, 560f, 470f)
        val m = BufferToView(bw, bh, 270, vw, vh)
        val out = m.map(bufferRect270(l, t, r, b))
        assertRect(expectedView(l, t, r, b), out)
        assertTrue(out.maxX - out.minX > 2 * (out.maxY - out.minY))
    }

    @Test fun rotation0And180() {
        // landscape upright buffer: no swap, 180 mirrors both axes
        val m0 = BufferToView(bw, bh, 0, 1920f, 1440f)
        assertRect(floatArrayOf(100f, 200f, 300f, 260f), m0.map(Quad.ofRect(100f, 200f, 300f, 260f)))
        val m180 = BufferToView(bw, bh, 180, 1920f, 1440f)
        assertRect(floatArrayOf(1920f - 300f, 1440f - 260f, 1920f - 100f, 1440f - 200f),
            m180.map(Quad.ofRect(100f, 200f, 300f, 260f)))
    }

    @Test fun textDirectionFollowsRotation() {
        // Rotating the buffer 90 deg clockwise turns its top edge into the right edge: moving down the buffer moves LEFT.
        val m = BufferToView(bw, bh, 90, vw, vh)
        val a = m.map(Pt(500f, 100f)); val b = m.map(Pt(500f, 300f))   // moving down in the buffer ...
        assertTrue(b.x < a.x)                                         // ... moves left on screen
        assertEquals(a.y, b.y, 1e-3f)
        val m270 = BufferToView(bw, bh, 270, vw, vh)
        val c = m270.map(Pt(500f, 100f)); val d = m270.map(Pt(500f, 300f))
        assertTrue(d.x > c.x)   // rotation 270 is the opposite: moving down moves right
    }

    @Test fun centreOfBufferIsCentreOfView() {
        for (rot in listOf(0, 90, 180, 270)) {
            val v = if (rot % 180 == 0) 1920f to 1440f else vw to vh
            val c = BufferToView(bw, bh, rot, v.first, v.second).map(Pt(bw / 2f, bh / 2f))
            assertEquals(v.first / 2f, c.x, 0.5f)
            assertEquals(v.second / 2f, c.y, 0.5f)
        }
    }

    /** The 1.0.0 bug: buffer coordinates were treated as upright. Documents what the phone showed. */
    @Test fun regression_bufferTreatedAsUprightGivesTallNarrowBox() {
        val (l, t, r, b) = listOf(600f, 900f, 820f, 980f)
        val buggy = ViewTransform(1440, 1920, vw, vh).map(bufferRect90(l, t, r, b))
        assertTrue(buggy.maxY - buggy.minY > buggy.maxX - buggy.minX)   // tall and narrow, as in the screenshots
        val fixed = BufferToView(bw, bh, 90, vw, vh).map(bufferRect90(l, t, r, b))
        assertTrue(fixed.maxX - fixed.minX > fixed.maxY - fixed.minY)
    }

    @Test fun screenshotCaseLandsOnTheLabel() {
        // Screenshot 1 of the field report (473x1024 view): label "6491" at x 170-225, y 455-475.
        val sw = 473f; val sh = 1024f
        val s = maxOf(sw / 1440f, sh / 1920f)
        val ox = (sw - 1440f * s) / 2f
        // label in upright picture coordinates (inverse FILL_CENTER), then into the buffer (rotation 90)
        val ul = (170f - ox) / s; val ur = (225f - ox) / s; val ut = 455f / s; val ub = 475f / s
        val out = BufferToView(bw, bh, 90, sw, sh).map(bufferRect90(ul, ut, ur, ub))
        assertRect(floatArrayOf(170f, 455f, 225f, 475f), out, 0.5f)
    }

    @Test fun lineQuadAndTextHelpers() {
        fun c(ch: Char, i: Int) = OcrChar(ch, Quad.ofRect(i * 10f, 0f, i * 10f + 10f, 20f))
        val line = OcrLine(listOf(c('6', 0), c('4', 1), OcrChar(' ', null), c('9', 3)))
        assertEquals("64 9", line.text)
        val q = line.quad!!
        assertEquals(0f, q.minX, 1e-4f); assertEquals(40f, q.maxX, 1e-4f)
    }
}
