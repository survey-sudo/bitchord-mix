package com.music.bitchord.qa

/**
 * Pure policy for the capture-QA receiver: capture bounds and the single
 * pinned pair match. Kept free of Android types so testQaReleaseUnitTest can
 * pin the exact refusal behavior (ambiguous/missing titles never queue).
 */
object QaCapturePolicy {

    const val DEFAULT_DURATION_SEC = 120
    const val MIN_DURATION_SEC = 5
    const val MAX_DURATION_SEC = 300

    /** One-shot bound: an arm always auto-stops; durations outside 5..300 s clamp. */
    fun clampDurationSec(raw: Int): Int = raw.coerceIn(MIN_DURATION_SEC, MAX_DURATION_SEC)

    sealed interface PairMatch {
        data class Found(
            val outId: String,
            val inId: String,
            val outTitle: String,
            val inTitle: String,
        ) : PairMatch

        data class Refused(val reason: String) : PairMatch
    }

    private val OUT_TOKENS = listOf("one", "kiss")
    private val IN_TOKENS = listOf("this", "is", "what", "you", "came", "for")

    private fun tokens(title: String): List<String> =
        title.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }

    /**
     * Resolve the one pinned pair from [entries] of (title, artist, videoId):
     * the outgoing track's title must start with the tokens "one kiss" and the
     * incoming title must start with "this is what you came for" (a suffix such
     * as "Festival" after those tokens is part of the same library title).
     * Exactly one candidate per side is required; zero or several on either
     * side refuses without queueing anything.
     */
    fun matchOneKissPair(entries: List<Triple<String, String, String>>): PairMatch {
        val outs = entries.filter { tokens(it.first).startsWith(OUT_TOKENS) }
        val ins = entries.filter { tokens(it.first).startsWith(IN_TOKENS) }
        return when {
            outs.isEmpty() -> PairMatch.Refused("out track not found: no library title starts with 'One Kiss'")
            ins.isEmpty() -> PairMatch.Refused("in track not found: no library title starts with 'This Is What You Came For'")
            outs.size > 1 -> PairMatch.Refused("ambiguous out track: ${outs.size} library titles start with 'One Kiss'")
            ins.size > 1 -> PairMatch.Refused("ambiguous in track: ${ins.size} library titles start with 'This Is What You Came For'")
            else -> PairMatch.Found(outs.single().third, ins.single().third, outs.single().first, ins.single().first)
        }
    }

    private fun List<String>.startsWith(prefix: List<String>): Boolean =
        size >= prefix.size && subList(0, prefix.size) == prefix
}
