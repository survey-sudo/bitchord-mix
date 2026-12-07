package com.music.bitchord.playback.smart

import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.djmix.StemWindowPlanner
import kotlin.math.ceil

/** Bounded overlapping regions, including the planner's additional graceful vocal-release tail. */
internal fun stemPrefetchWindows(duration: Double, audibleEnd: Double?, outgoing: Boolean): List<Pair<Double, Double>> {
    if (!duration.isFinite() || duration <= 0.0) return emptyList()
    val end = if (outgoing) audibleEnd?.takeIf { it.isFinite() && it > 0.0 }?.coerceAtMost(duration) ?: duration
        else minOf(90.0, duration * .45)
    val start = if (outgoing) duration * .55 else 0.0
    if (end <= start) return emptyList()
    val cap = AutomixV2Stems.maxRegionSeconds.coerceAtMost(48.0)
    if (!cap.isFinite() || cap <= 0.0) return emptyList()
    val span = end - start
    if (span <= cap) return listOf(start to end)
    val requiredSpan = StemWindowPlanner.STEM_WINDOW_MAX_SEC + StemWindowPlanner.GRACEFUL_RELEASE_EXTRA_SEC
    val step = (cap - requiredSpan).takeIf { it > 0.0 } ?: (cap / 2)
    val count = ceil((span - cap) / step).toInt() + 1
    return List(count) { index ->
        val from = start + (span - cap) * index / (count - 1)
        from to (from + cap)
    }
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
