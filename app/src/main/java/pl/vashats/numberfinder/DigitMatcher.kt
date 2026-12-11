package pl.vashats.numberfinder

/** One recognised character with its box; [box] is null for synthetic gaps (space between words). */
data class OcrChar(val ch: Char, val box: Quad?)

/** One recognised text line, flattened to characters. */
data class OcrLine(val chars: List<OcrChar>) {
    val text: String get() = chars.joinToString("") { it.ch.toString() }

    /** Box around the whole line (first char's left edge to last char's right edge), or null. */
    val quad: Quad?
        get() {
            val a = chars.firstOrNull { it.box != null }?.box ?: return null
            val b = chars.lastOrNull { it.box != null }?.box ?: return null
            return Quad(a.tl, b.tr, b.br, a.bl)
        }
}

data class Match(val box: Quad, val fuzzy: Boolean)

/**
 * Finds a digit sequence (e.g. "4821") in OCR lines.
 *
 *  - Spaces, dots, commas and dashes between digits are ignored ("48 21", "48.21", "48-21" match).
 *  - Optionally tolerates the common OCR digit confusions O/o/D->0, I/l/|->1, S->5, B->8, Z->2, G->6,
 *    but only when it is safe: the confusable letter must sit in a "word" made only of digits and
 *    look-alikes (so "ABS" or "BIS" never light up), the match needs mostly real digits, and the
 *    number of substituted characters is capped (see [maxFuzzy]).
 *  - A match must be a whole number: it never lights up inside a longer digit string (6461 vs 64615).
 *  - Any other letter breaks a sequence, so digits from different words never join across a letter.
 *  - Only the matching characters are boxed: a quad from the first to the last matched character.
 */
object DigitMatcher {

    private enum class Kind { DIGIT, LOOKALIKE, SEPARATOR, OTHER }

    private val lookalike = mapOf(
        'O' to '0', 'o' to '0', 'D' to '0',
        'I' to '1', 'l' to '1', '|' to '1',
        'S' to '5',
        'B' to '8',
        'Z' to '2',
        'G' to '6',
    )

    private val separators = setOf(' ', '.', ',', '-', '\u2013', '\u2014', '\u2212', '\u00A0', '\u2009')

    private fun kind(c: Char): Kind = when {
        c in '0'..'9' -> Kind.DIGIT
        c in lookalike -> Kind.LOOKALIKE
        c in separators -> Kind.SEPARATOR
        else -> Kind.OTHER
    }

    /** Max number of look-alike substitutions allowed in one match of [queryLength] digits. */
    fun maxFuzzy(queryLength: Int): Int = (queryLength - 1) / 3   // 1-3 -> 0, 4-6 -> 1, 7-9 -> 2

    /** Keeps only the ASCII digits of what the user typed. */
    fun normalizeQuery(input: String): String = input.filter { it in '0'..'9' }

    private data class Token(val digit: Char, val fuzzy: Boolean, val index: Int)

    fun find(lines: List<OcrLine>, rawQuery: String, allowFuzzy: Boolean = true): List<Match> {
        val query = normalizeQuery(rawQuery)
        if (query.isEmpty()) return emptyList()
        val out = ArrayList<Match>()
        for (line in lines) findInLine(line, query, allowFuzzy, out)
        return out
    }

    private fun findInLine(line: OcrLine, query: String, allowFuzzy: Boolean, out: MutableList<Match>) {
        val chars = line.chars
        val kinds = chars.map { kind(it.ch) }

        // Split the line into "runs" (maximal stretches without separators) and mark the runs in which
        // look-alike letters are trusted: only digits + look-alikes, with at least one real digit.
        val trusted = BooleanArray(chars.size)
        var i = 0
        while (i < chars.size) {
            if (kinds[i] == Kind.SEPARATOR) { i++; continue }
            var j = i
            var onlyNumeric = true
            var hasDigit = false
            while (j < chars.size && kinds[j] != Kind.SEPARATOR) {
                when (kinds[j]) {
                    Kind.DIGIT -> hasDigit = true
                    Kind.LOOKALIKE -> {}
                    else -> onlyNumeric = false
                }
                j++
            }
            if (onlyNumeric && hasDigit) for (k in i until j) trusted[k] = true
            i = j
        }

        // Does the raw character at [idx] belong to a number (so a match touching it is only part of a longer number)?
        val continues: (Int) -> Boolean = { idx ->
            idx in chars.indices && (kinds[idx] == Kind.DIGIT || (kinds[idx] == Kind.LOOKALIKE && trusted[idx]))
        }

        // Build segments of tokens; any "other" character (or an untrusted look-alike) ends a segment.
        val segment = ArrayList<Token>()
        fun flush() {
            matchSegment(segment, query, chars, allowFuzzy, continues, out)
            segment.clear()
        }
        for (k in chars.indices) {
            when (kinds[k]) {
                Kind.DIGIT -> segment.add(Token(chars[k].ch, false, k))
                Kind.LOOKALIKE ->
                    if (allowFuzzy && trusted[k]) segment.add(Token(lookalike.getValue(chars[k].ch), true, k))
                    else flush()
                Kind.SEPARATOR -> {}
                Kind.OTHER -> flush()
            }
        }
        flush()
    }

    private fun matchSegment(
        seg: List<Token>, query: String, chars: List<OcrChar>, allowFuzzy: Boolean,
        continues: (Int) -> Boolean, out: MutableList<Match>,
    ) {
        val n = query.length
        if (seg.size < n) return
        val cap = if (allowFuzzy) maxFuzzy(n) else 0
        var s = 0
        while (s + n <= seg.size) {
            var fuzzy = 0
            var ok = true
            for (q in 0 until n) {
                val t = seg[s + q]
                if (t.digit != query[q]) { ok = false; break }
                if (t.fuzzy) fuzzy++
            }
            // Whole-token rule: the match must not touch further digits (6461 is not found inside 64615 or 26461).
            // Separators are ignored *inside* a match but end the token at its edges ("6461 5" has token 6461).
            val wholeToken = ok && !continues(seg[s].index - 1) && !continues(seg[s + n - 1].index + 1)
            if (ok && wholeToken && fuzzy <= cap) {
                val box = boxOf(chars, seg[s].index, seg[s + n - 1].index)
                if (box != null) out.add(Match(box, fuzzy > 0))
                s += n   // non-overlapping
            } else {
                s++
            }
        }
    }

    /** Quad spanning characters [first]..[last] of a line (uses the first char's left edge and the last char's right edge). */
    internal fun boxOf(chars: List<OcrChar>, first: Int, last: Int): Quad? {
        val a = chars[first].box ?: return null
        val b = chars[last].box ?: return null
        return Quad(a.tl, b.tr, b.br, a.bl)
    }
}
