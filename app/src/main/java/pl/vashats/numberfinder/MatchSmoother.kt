package pl.vashats.numberfinder

/**
 * OCR on a moving camera misses a frame now and then; without this the red boxes would flicker.
 * Keeps the last non-empty result for [holdMs] after matches disappear.
 */
class MatchSmoother(private val holdMs: Long = 800L) {
    private var last: List<Match> = emptyList()
    private var lastNonEmptyAt = Long.MIN_VALUE

    fun update(now: Long, matches: List<Match>): List<Match> {
        if (matches.isNotEmpty()) {
            last = matches
            lastNonEmptyAt = now
            return matches
        }
        return if (last.isNotEmpty() && now - lastNonEmptyAt <= holdMs) last else emptyList<Match>().also { last = it }
    }

    fun reset() { last = emptyList(); lastNonEmptyAt = Long.MIN_VALUE }
}
