package pl.vashats.numberfinder

import org.junit.Assert.*
import org.junit.Test

class DigitMatcherTest {

    /** Builds a line where every char is 10 wide, 20 tall, starting at x = [x0], y = [y0]; ' ' gets no box... except we give it one like a real gap. */
    private fun line(text: String, x0: Float = 0f, y0: Float = 0f, w: Float = 10f): OcrLine =
        OcrLine(text.mapIndexed { i, c ->
            val l = x0 + i * w
            OcrChar(c, if (c == '\u0000') null else Quad.ofRect(l, y0, l + w, y0 + 20f))
        })

    private fun find(q: String, vararg texts: String, fuzzy: Boolean = true) =
        DigitMatcher.find(texts.map { line(it) }, q, fuzzy)

    @Test fun exactMatchBoxesOnlyTheDigits() {
        val m = find("6461", "LOC 6461 A")
        assertEquals(1, m.size)
        assertEquals(40f, m[0].box.minX, 0.001f)      // starts at index 4
        assertEquals(80f, m[0].box.maxX, 0.001f)      // ends after index 7
        assertFalse(m[0].fuzzy)
    }

    @Test fun emptyOrNonDigitQueryFindsNothing() {
        assertTrue(find("", "6461").isEmpty())
        assertTrue(find("abc", "6461").isEmpty())
    }

    @Test fun queryKeepsOnlyDigits() = assertEquals("6461", DigitMatcher.normalizeQuery(" 64-61x"))

    @Test fun wholeTokenOnly() {
        assertTrue(find("6461", "64615").isEmpty())
        assertTrue(find("6461", "26461").isEmpty())
        assertTrue(find("6461", "64 615").isEmpty())
        assertEquals(1, find("6461", "6461").size)
        assertEquals(1, find("6461", "6461 5").size)       // the 5 is a separate token
        assertEquals(1, find("6461", "6461-2").size)
        assertEquals(1, find("6461", "No.6461").size)
        assertEquals(1, find("6461", "A6461B").size)
    }

    @Test fun separatorsInsideAreIgnored() {
        for (t in listOf("64 61", "64.61", "64-61", "6 4 6 1", "64,61", "64\u00A061")) {
            val m = find("6461", t)
            assertEquals(t, 1, m.size)
            assertEquals(0f, m[0].box.minX, 0.001f)
            assertEquals(t.length * 10f, m[0].box.maxX, 0.001f)
        }
    }

    @Test fun otherLettersBreakSequences() {
        assertTrue(find("6461", "64A61").isEmpty())
        assertTrue(find("6461", "64 AB 61").isEmpty())
    }

    @Test fun multipleOccurrencesAcrossLines() {
        val m = DigitMatcher.find(listOf(line("6461"), line("x 6461 6463 6461", y0 = 100f)), "6461")
        assertEquals(3, m.size)
    }

    @Test fun neighbourLabelsDoNotMatch() {
        val lines = listOf("6463", "6421", "6119", "6461").map { line(it) }
        assertEquals(1, DigitMatcher.find(lines, "6461").size)
        assertEquals(0, DigitMatcher.find(lines, "6462").size)
    }

    // ---- OCR confusions ----

    @Test fun fuzzyLookalikesAreAcceptedInNumericWords() {
        assertEquals(1, find("6461", "646l").size)    // l -> 1
        assertEquals(1, find("6461", "646I").size)
        assertEquals(1, find("6461", "646|").size)
        assertEquals(1, find("1005", "1OO5".replace("OO", "O0")).size)   // 1O05
        assertEquals(1, find("6085", "6O8S".replace("S", "5")).size)
        assertEquals(1, find("6461", "G461").size)
        assertEquals(1, find("2461", "Z461").size)
        assertEquals(1, find("8461", "B461").size)
        assertEquals(1, find("5461", "S461").size)
        assertEquals(1, find("0461", "D461").size)
        assertTrue(find("6461", "646l")[0].fuzzy)
    }

    @Test fun fuzzyCanBeDisabledAndIsCapped() {
        assertTrue(find("6461", "646l", fuzzy = false).isEmpty())
        assertTrue(find("6461", "G46l").isEmpty())      // two substitutions in 4 digits: too loose
        assertTrue(find("461", "46l").isEmpty())        // short queries: exact only
    }

    @Test fun fuzzyNeverFiresInsideWords() {
        assertTrue(find("8115", "BIS").isEmpty())
        assertTrue(find("8115", "BIS 15").isEmpty())
        assertTrue(find("8461", "AB461").isEmpty())     // B is part of the word "AB461"
        assertTrue(find("0461", "DE461").isEmpty())
        assertTrue(find("1234", "SIZE 234").isEmpty())
    }

    @Test fun fuzzyNeedsRealDigitsInTheWord() {
        assertTrue(find("5555", "SSSS").isEmpty())
        assertTrue(find("1000", "lOOO").isEmpty())
    }

    @Test fun maxFuzzyScale() {
        assertEquals(0, DigitMatcher.maxFuzzy(3))
        assertEquals(1, DigitMatcher.maxFuzzy(4))
        assertEquals(1, DigitMatcher.maxFuzzy(6))
        assertEquals(2, DigitMatcher.maxFuzzy(7))
    }

    // ---- boxes ----

    @Test fun rotatedTextKeepsCornerGeometry() {
        // text running down-right at 45deg: boxes are parallelograms; first/last chars define the quad
        fun q(i: Int) = Quad(Pt(i * 10f, i * 10f), Pt(i * 10f + 10, i * 10f + 10), Pt(i * 10f + 5, i * 10f + 20), Pt(i * 10f - 5, i * 10f + 10))
        val line = OcrLine("6461".mapIndexed { i, c -> OcrChar(c, q(i)) })
        val m = DigitMatcher.find(listOf(line), "6461")
        assertEquals(1, m.size)
        assertEquals(q(0).tl, m[0].box.tl)
        assertEquals(q(3).tr, m[0].box.tr)
        assertEquals(q(3).br, m[0].box.br)
        assertEquals(q(0).bl, m[0].box.bl)
    }

    @Test fun subMatchBoxesOnlyTheNumber() {
        val m = find("4821", "SN 4821 OK")[0]
        assertEquals(30f, m.box.minX, 0.001f)
        assertEquals(70f, m.box.maxX, 0.001f)
    }

    @Test fun labelLikeFixture() {
        // A bin label: bold 4-digit number on the first line, tiny text below, as in the warehouse shelves.
        val label = listOf(
            line("6461", x0 = 100f, y0 = 50f, w = 20f),
            line("PP 120x80 kg 25", x0 = 100f, y0 = 80f, w = 6f),
            line("2026-12-11", x0 = 100f, y0 = 95f, w = 6f),
        )
        val shelf = label + listOf("6463", "6421", "6119").mapIndexed { i, s -> line(s, x0 = 300f + i * 200, y0 = 50f, w = 20f) }
        val m = DigitMatcher.find(shelf, "6461")
        assertEquals(1, m.size)
        assertEquals(100f, m[0].box.minX, 0.001f)
        assertEquals(180f, m[0].box.maxX, 0.001f)
        assertEquals(50f, m[0].box.minY, 0.001f)
        // a year/date fragment must not trigger 2026 -> "2026-12-11" does contain 2026 as a token, which is expected
        assertEquals(1, DigitMatcher.find(shelf, "2026").size)
        assertTrue(DigitMatcher.find(shelf, "6120").isEmpty())
    }
}
