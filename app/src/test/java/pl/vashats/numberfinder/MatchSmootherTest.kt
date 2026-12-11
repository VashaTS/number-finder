package pl.vashats.numberfinder

import org.junit.Assert.*
import org.junit.Test

class MatchSmootherTest {
    private val m = Match(Quad.ofRect(0f, 0f, 1f, 1f), false)

    @Test fun holdsThenDrops() {
        val s = MatchSmoother(800)
        assertEquals(listOf(m), s.update(1000, listOf(m)))
        assertEquals(listOf(m), s.update(1500, emptyList()))      // missed frame: still shown
        assertEquals(listOf(m), s.update(1800, emptyList()))
        assertTrue(s.update(1801, emptyList()).isEmpty())          // > 800 ms: gone
        assertTrue(s.update(1900, emptyList()).isEmpty())
    }

    @Test fun newResultReplaces() {
        val s = MatchSmoother(800)
        val m2 = Match(Quad.ofRect(5f, 5f, 6f, 6f), false)
        s.update(0, listOf(m))
        assertEquals(listOf(m2), s.update(100, listOf(m2)))
    }

    @Test fun resetClears() {
        val s = MatchSmoother(800)
        s.update(0, listOf(m)); s.reset()
        assertTrue(s.update(10, emptyList()).isEmpty())
    }
}
