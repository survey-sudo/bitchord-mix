package com.music.bitchord.playback.smart

import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.djmix.StemWindowPlanner
import kotlinx.coroutines.delay

/**
 * Bounded overlapping regions, including the planner's additional graceful vocal-release tail.
 *
 * Together the regions guarantee that any window of [StemWindowPlanner.STEM_WINDOW_MAX_SEC] + [StemWindowPlanner.GRACEFUL_RELEASE_EXTRA_SEC]
 * inside the span lies wholly inside one region, because the cache only serves a request that a single
 * cached region contains. [coveredThrough] (window start, window span) reports the end of the latest
 * already-cached region containing that window, or null. Regions another plan already separated are
 * not separated again: the plan resumes where the cache's reach ends, so a refined track end or a
 * retried prefetch (which shifts every evenly spread tile) no longer pays full SCNet a second time.
 * Empty when the span is invalid or everything in it is already covered.
 */
internal fun stemPrefetchWindows(
    duration: Double,
    audibleEnd: Double?,
    outgoing: Boolean,
    coveredThrough: (startSec: Double, spanSec: Double) -> Double? = { _, _ -> null },
): List<Pair<Double, Double>> {
    if (!duration.isFinite() || duration <= 0.0) return emptyList()
    val end = if (outgoing) audibleEnd?.takeIf { it.isFinite() && it > 0.0 }?.coerceAtMost(duration) ?: duration
        else minOf(90.0, duration * .45)
    val start = if (outgoing) duration * .55 else 0.0
    if (end <= start) return emptyList()
    val cap = AutomixV2Stems.maxRegionSeconds.coerceAtMost(48.0)
    if (!cap.isFinite() || cap <= 0.0) return emptyList()
    val span = end - start
    if (span <= cap) {
        return if (coveredThrough(start, span)?.let { it >= end - COVERAGE_EPSILON_SEC } == true) emptyList()
        else listOf(start to end)
    }
    val requiredSpan = (StemWindowPlanner.STEM_WINDOW_MAX_SEC + StemWindowPlanner.GRACEFUL_RELEASE_EXTRA_SEC).takeIf { cap > it } ?: (cap / 2)
    val lastWindowStart = end - requiredSpan
    val windows = ArrayList<Pair<Double, Double>>(4)
    var from = start
    while (from <= lastWindowStart + COVERAGE_EPSILON_SEC) {
        // A cached region [a, b] serves every window starting in [a, b - requiredSpan].
        val reach = coveredThrough(from, requiredSpan)?.let { it - requiredSpan }
        if (reach != null) {
            if (reach >= lastWindowStart - COVERAGE_EPSILON_SEC) break
            if (reach > from + COVERAGE_EPSILON_SEC) { from = reach; continue }
        }
        val windowEnd = minOf(from + cap, end)
        windows += maxOf(start, windowEnd - cap) to windowEnd
        if (windowEnd >= end - COVERAGE_EPSILON_SEC) break
        // The next region must start where this one stops serving windows, or a window between falls in a gap.
        from = windowEnd - requiredSpan
    }
    return windows
}

private const val COVERAGE_EPSILON_SEC = 1e-6

/**
 * Seconds of audio still needing separation from window [fromIndex] onward:
 * windows the cache already covers are excluded (they cost no separation, and
 * counting them in a schedule estimate wrongly refuses work that would fit —
 * warm caches are the cheapest case, not the most expensive). The caller owns
 * the cache probe ([covered] by window index); this is pure list arithmetic.
 */
internal fun uncoveredRemainingSecs(
    windows: List<Pair<Double, Double>>,
    fromIndex: Int,
    chunksDone: (index: Int) -> Int = { 0 },
    covered: (index: Int) -> Boolean,
): List<Double> = windows.drop(fromIndex).mapIndexedNotNull { offset, (start, end) ->
    if (covered(fromIndex + offset)) null else secondsAfterChunks(end - start, chunksDone(fromIndex + offset))
}

/** The length whose cost is what is left of a [seconds] window once [done] of its chunks are finished. */
internal fun secondsAfterChunks(seconds: Double, done: Int): Double {
    if (done <= 0) return seconds
    return StemChunks.maxSeconds((StemChunks.count(seconds) - done).coerceAtLeast(1))
}

/**
 * Wave 6: order prefetch tiles by proximity to the deck's likely anchor (the
 * analysed mix-out point for the outgoing deck, mix-in for the incoming), so
 * the window the eventual plan most likely needs is separated first instead
 * of an arbitrary tile. Same window set, same stems — order only. A window
 * containing the anchor sorts first (distance 0, ties by nearest start).
 * An unusable anchor leaves the order untouched.
 */
internal fun orderStemWindowsByAnchor(
    windows: List<Pair<Double, Double>>,
    anchorSec: Double,
): List<Pair<Double, Double>> {
    if (!anchorSec.isFinite() || anchorSec <= 0.0 || windows.size < 2) return windows
    fun distance(window: Pair<Double, Double>): Double = when {
        anchorSec < window.first -> window.first - anchorSec
        anchorSec > window.second -> anchorSec - window.second
        else -> 0.0
    }
    // Containing windows tie at distance 0; prefer the start nearest the anchor.
    return windows.sortedWith(compareBy({ distance(it) }, { kotlin.math.abs(it.first - anchorSec) }))
}

/** Blocking queue-lane work. Settings and cancellation are checked again before each costly stage. */
internal fun prefetchStemWindows(
    windows: List<Pair<Double, Double>>,
    enabled: () -> Boolean,
    shouldAbort: () -> Boolean,
    decode: (Double, Double) -> LoopRegion?,
    cached: (LoopRegion) -> StemSet?,
    separate: (LoopRegion) -> StemSet?,
    onResult: (Double, String, StemSet?) -> Unit,
) {
    for ((start, end) in windows) {
        if (!enabled() || shouldAbort()) return
        val pcm = decode(start, end)
        if (!enabled() || shouldAbort()) return
        if (pcm == null) {
            onResult(start, "absent", null)
            continue
        }
        val hit = cached(pcm)
        if (hit != null) {
            onResult(start, "cached", hit)
            continue
        }
        if (!enabled() || shouldAbort()) return
        val stems = separate(pcm)
        onResult(start, if (stems == null) "absent" else "computed", stems)
    }
}

/**
 * Why background stem separation must hold off right now, or null when the cores and the shared
 * heavy-job permit are free for it. Stems are opportunistic: analysis of the pair, the pair's
 * floor preparation (reserved from admission until PREPARED), its required decodes, a native
 * session build and a mix that is rendering all come first, in that order of precedence. The
 * caller decides what to do about it; this never disables stems.
 */
internal fun stemYieldReason(
    mixCritical: Boolean,
    renderBuilding: Boolean,
    analysisPending: Boolean,
    decodePending: Boolean,
    planningPending: Boolean = false,
    floorPending: Boolean = false,
): String? = when {
    mixCritical -> "mix"
    renderBuilding -> "render"
    analysisPending -> "analysis"
    floorPending -> "floor"
    planningPending -> "planning"
    decodePending -> "decode"
    else -> null
}

internal const val STEM_ADMISSION_POLL_MS = 250L

/**
 * Suspends until [yieldReason] reports that nothing pair-critical is pending, then returns true.
 * Returns false when [giveUp] fires first. The wait holds no heavy-job permit and no lane, so the
 * work being yielded to is never queued behind it. [onWaiting] is told each distinct reason once.
 * When [coverageReady] is true the wait ends successfully so the caller can take the cache path
 * without fresh separation.
 */
internal suspend fun awaitStemAdmission(
    yieldReason: () -> String?,
    giveUp: () -> Boolean,
    pollMs: Long = STEM_ADMISSION_POLL_MS,
    onWaiting: (String) -> Unit = {},
    coverageReady: () -> Boolean = { false },
): Boolean {
    var announced: String? = null
    while (true) {
        if (giveUp()) return false
        if (coverageReady()) return true
        val reason = yieldReason() ?: return true
        if (reason != announced) {
            announced = reason
            onWaiting(reason)
        }
        delay(pollMs)
    }
}
