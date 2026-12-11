package pl.vashats.numberfinder

import org.junit.Assert.*
import org.junit.Test

class ViewTransformTest {

    @Test fun uprightSizeSwapsFor90And270() {
        assertEquals(4000 to 3000, ViewTransform.uprightSize(4000, 3000, 0))
        assertEquals(3000 to 4000, ViewTransform.uprightSize(4000, 3000, 90))
        assertEquals(4000 to 3000, ViewTransform.uprightSize(4000, 3000, 180))
        assertEquals(3000 to 4000, ViewTransform.uprightSize(4000, 3000, 270))
        assertEquals(3000 to 4000, ViewTransform.uprightSize(4000, 3000, -90))
    }

    @Test fun sameAspectIsPlainScale() {
        val t = ViewTransform(1440, 1920, 1080f, 1440f)    // 3:4 into 3:4
        assertEquals(0.75f, t.scale, 1e-6f)
        assertEquals(0f, t.offsetX, 1e-3f)
        assertEquals(0f, t.offsetY, 1e-3f)
        val p = t.map(Pt(1440f, 1920f))
        assertEquals(1080f, p.x, 1e-3f)
        assertEquals(1440f, p.y, 1e-3f)
    }

    @Test fun tallerViewCropsSides() {
        // upright image 1440x1920 (3:4) shown FILL_CENTER in a 1080x2340 view (taller, ~9:19.5): height fits, width overflows.
        val t = ViewTransform(1440, 1920, 1080f, 2340f)
        assertEquals(2340f / 1920f, t.scale, 1e-6f)
        val scaledW = 1440 * t.scale
        assertEquals((1080f - scaledW) / 2f, t.offsetX, 1e-3f)
        assertTrue(t.offsetX < 0f)
        assertEquals(0f, t.offsetY, 1e-3f)
        // image centre maps to view centre
        val c = t.map(Pt(720f, 960f))
        assertEquals(540f, c.x, 1e-3f)
        assertEquals(1170f, c.y, 1e-3f)
        // image left edge is off-screen
        assertTrue(t.map(Pt(0f, 0f)).x < 0f)
    }

    @Test fun widerViewCropsTopAndBottom() {
        val t = ViewTransform(1000, 2000, 1000f, 1000f)    // very tall image into a square view
        assertEquals(1f, t.scale, 1e-6f)
        assertEquals(-500f, t.offsetY, 1e-3f)
        assertEquals(500f, t.map(Pt(0f, 1000f)).y, 1e-3f)
    }

    @Test fun mapsQuadsPointwise() {
        val t = ViewTransform(100, 200, 200f, 400f)
        val q = t.map(Quad.ofRect(10f, 20f, 30f, 40f))
        assertEquals(20f, q.minX, 1e-3f); assertEquals(60f, q.maxX, 1e-3f)
        assertEquals(40f, q.minY, 1e-3f); assertEquals(80f, q.maxY, 1e-3f)
    }

    @Test fun visibility() {
        assertTrue(ViewTransform.isVisible(Quad.ofRect(10f, 10f, 20f, 20f), 100f, 100f))
        assertTrue(ViewTransform.isVisible(Quad.ofRect(-5f, 10f, 5f, 20f), 100f, 100f))
        assertFalse(ViewTransform.isVisible(Quad.ofRect(-30f, 10f, -5f, 20f), 100f, 100f))
        assertFalse(ViewTransform.isVisible(Quad.ofRect(10f, 120f, 20f, 140f), 100f, 100f))
    }

    @Test fun sliceSplitsAlongEdges() {
        val q = Quad.ofRect(0f, 0f, 40f, 10f)
        val s = MlKitAdapterSliceAccess.slice(q, 1, 4)
        assertEquals(10f, s.minX, 1e-4f); assertEquals(20f, s.maxX, 1e-4f)
    }
}

/** Lives in the test source set so the production object stays small. */
private object MlKitAdapterSliceAccess {
    fun slice(q: Quad, i: Int, n: Int) = MlKitAdapter.slice(q, i, n)
}
