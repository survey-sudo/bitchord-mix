package com.music.bitchord.qa

import com.music.bitchord.playback.djmix.EngineMixReceipt
import com.music.bitchord.playback.engine.QaCaptureTimebase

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

    /**
     * A displayed B position can advance for many bars before the native handover.
     * Report the available tail on the tap's frame axis. The caller decides how
     * much post-roll it needs. A live tap has no final WAV frame count yet.
     * Once closed, the file ends at start + [writtenFrames]: a block still being
     * pushed while the tap closes moves endFrame past the audio that was saved.
     */
    internal fun capturedTailFrames(
        tap: QaCaptureTimebase?,
        receipt: EngineMixReceipt?,
        writtenFrames: Long? = null,
    ): Long? {
        if (tap == null || receipt == null || tap.failed || tap.droppedFrames != 0L ||
            tap.discontinuities != 0L || tap.startFrame < 0L || tap.endFrame <= tap.startFrame ||
            (writtenFrames != null && writtenFrames !in 0L..(tap.endFrame - tap.startFrame))
        ) return null
        val end = if (writtenFrames == null) tap.endFrame else tap.startFrame + writtenFrames
        if (receipt.outcome != "DONE" || receipt.safetyNet ||
            receipt.originFrame < tap.startFrame || receipt.handoverFrame <= receipt.originFrame ||
            receipt.handoverFrame > end
        ) return null
        return end - receipt.handoverFrame
    }

    /** Engine frames per millisecond at the engine's fixed 48 kHz rate (its own /48). */
    const val FRAMES_PER_MS = 48L

    /**
     * Raw engine-axis milliseconds for an engine frame count: `frame / 48`,
     * truncating toward zero exactly as the engine's own ms conversions do
     * (error < 1 ms). The result is ms on the ENGINE's timeline — cumulative
     * for head/heard, per-active-deck for source — NOT a song position. It is
     * comparable to another raw clock or a MixTimeline frame on the same axis
     * and generation, and (only in steady state on one deck) sourceClockMsRaw
     * to that deck's song position. Across a takeover/handover the raw axes
     * belong to different songs: never diff a raw clock against a displayed
     * song position there.
     */
    fun framesToMsRaw(frame: Long): Long = frame / FRAMES_PER_MS

    /**
     * Whether the UI's live reading and the controller's reading describe the
     * same queue item: same mediaId, and same queue entry when both sides know
     * one (a track queued twice is two entries; an unknown entry on either
     * side cannot disprove the match — the same guard the UI poll applies).
     * Null when either mediaId is missing: identity unknown, not mismatched.
     */
    fun liveMatchesController(
        liveMediaId: String?,
        liveQueueEntryId: String?,
        controllerMediaId: String?,
        controllerQueueEntryId: String?,
    ): Boolean? {
        if (liveMediaId == null || controllerMediaId == null) return null
        return liveMediaId == controllerMediaId &&
            (liveQueueEntryId == null || controllerQueueEntryId == null ||
                liveQueueEntryId == controllerQueueEntryId)
    }

    /**
     * `displayedPositionMs - livePositionMs`, recorded only on an identity
     * match: the controller's extrapolation error against the live reading at
     * the same sample instant. Null on mismatch/unknown identity or a missing
     * reading, so track B's playhead is never diffed against track A's.
     */
    fun displayedMinusLiveMs(
        displayedPositionMs: Long?,
        livePositionMs: Long?,
        identityMatchesController: Boolean?,
    ): Long? =
        if (identityMatchesController == true && displayedPositionMs != null && livePositionMs != null) {
            displayedPositionMs - livePositionMs
        } else {
            null
        }

    sealed interface PairMatch {
        data class Found(
            val outId: String,
            val inId: String,
            val outTitle: String,
            val inTitle: String,
        ) : PairMatch

        data class Refused(val reason: String) : PairMatch
    }

    /** One library row as the QA receiver sees it (downloaded + local music, deduped by mediaId). */
    data class LibraryTrack(
        val mediaId: String,
        val title: String,
        val artist: String,
        val durationMs: Long? = null,
    )

    /** `mm:ss` / `hh:mm:ss` (and plain seconds) library duration text to milliseconds, null when unknown. */
    fun parseDurationMs(durationText: String?): Long? {
        val parts = durationText?.split(':')?.map { it.trim().toLongOrNull() } ?: return null
        if (parts.isEmpty() || parts.any { it == null || it < 0 }) return null
        val seconds = parts.fold(0L) { total, part -> total * 60L + requireNotNull(part) }
        return seconds * 1000L
    }

    private sealed interface Side {
        data class Ok(val track: LibraryTrack) : Side
        data class Refused(val reason: String) : Side
    }

    private fun resolveSide(
        tracks: List<LibraryTrack>,
        side: String,
        id: String?,
        title: String?,
    ): Side {
        if (!id.isNullOrBlank()) {
            val hit = tracks.firstOrNull { it.mediaId == id }
                ?: return Side.Refused("Unknown library mediaId: $id")
            return Side.Ok(hit)
        }
        if (!title.isNullOrBlank()) {
            val hits = tracks.filter { it.title.equals(title, ignoreCase = true) }
            return when (hits.size) {
                1 -> Side.Ok(hits.single())
                0 -> Side.Refused("no library title matches $side title '$title'")
                else -> Side.Refused("ambiguous $side title '$title': ${hits.size} library tracks match")
            }
        }
        return Side.Refused("missing $side track: pass ${side}Id (or ${side}Title fallback)")
    }

    /**
     * Resolve an arbitrary pair for the QA `PAIR` action. Primary identity is the library
     * mediaId (`outId`/`inId`), validated against the downloaded library exactly like
     * devctl's `pair` branch; an unknown id refuses with `Unknown library mediaId: <id>`.
     * A side without an id may fall back to an exact, case-insensitive title match
     * (`outTitle`/`inTitle`, or `title` as an alias for the outgoing side).
     */
    fun resolvePair(
        tracks: List<LibraryTrack>,
        outId: String?,
        inId: String?,
        outTitle: String? = null,
        inTitle: String? = null,
    ): PairMatch {
        val out = when (val side = resolveSide(tracks, "out", outId, outTitle)) {
            is Side.Refused -> return PairMatch.Refused(side.reason)
            is Side.Ok -> side.track
        }
        val inn = when (val side = resolveSide(tracks, "in", inId, inTitle)) {
            is Side.Refused -> return PairMatch.Refused(side.reason)
            is Side.Ok -> side.track
        }
        return PairMatch.Found(out.mediaId, inn.mediaId, out.title, inn.title)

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
