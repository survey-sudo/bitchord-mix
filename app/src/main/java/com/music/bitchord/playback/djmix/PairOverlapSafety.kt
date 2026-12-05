package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.smart.EnergySample
import com.music.bitchord.playback.smart.FilterTransitionVariant
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TransitionPlan
import com.music.bitchord.playback.smart.TransitionStyle
import com.music.bitchord.playback.smart.VOCAL_ACTIVE_THRESHOLD
import com.music.bitchord.playback.smart.alignTempoOctave
import com.music.bitchord.playback.smart.vocalActivityBetween
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Forbids a dual-deck unbeatmatched overlap (both decks at 1.0x, [TransitionStyle.EQUAL_POWER]
 * or any other unity-rate stack) when the pair cannot share a beat grid.
 *
 * Half-time and double-time are folded through [alignTempoOctave] before the 4% test, so
 * 80 BPM against 160 BPM is not a tempo clash.
 */
internal data class PairOverlapEvidence(
    val bothAnalyzed: Boolean,
    val coarseDecline: Boolean,
    val outgoingBpm: Double,
    val incomingBpm: Double,
    val outgoingTailPercussionHigh: Boolean,
    val incomingHeadPercussionHigh: Boolean,
    val outgoingTailVocalActive: Boolean,
    val incomingHeadVocalActive: Boolean,
)

internal data class PairOverlapVerdict(
    val reasons: List<String>,
    val foldedTempoDelta: Double,
) {
    val forbidsUnbeatmatchedOverlap: Boolean get() = reasons.isNotEmpty()

    /** Tempo is the only objection, so a real beatmatched blend may still be evaluated. */
    val tempoOnly: Boolean get() = reasons.singleOrNull() == FOLDED_TEMPO

    companion object {
        const val FOLDED_TEMPO = "folded_tempo_delta"
        const val UNANALYZED = "unanalyzed"
        const val COARSE_DECLINE = "coarse_decline"
        const val DUAL_PERCUSSION = "dual_percussion"
        const val DUAL_VOCAL = "dual_vocal"
    }
}

internal object PairOverlapSafetyPredicate {
    const val MAX_FOLDED_TEMPO_DELTA = 0.04

    fun foldedTempoDelta(outgoingBpm: Double, incomingBpm: Double): Double {
        if (!outgoingBpm.isFinite() || !incomingBpm.isFinite() || outgoingBpm <= 0.0 || incomingBpm <= 0.0) {
            return Double.POSITIVE_INFINITY
        }
        val folded = alignTempoOctave(outgoingBpm, incomingBpm)
        if (!folded.isFinite() || folded <= 0.0) return Double.POSITIVE_INFINITY
        return abs(folded / outgoingBpm - 1.0)
    }

    fun evidence(
        outgoing: TrackAnalysis,
        incoming: TrackAnalysis,
        bothAnalyzed: Boolean,
        coarseDecline: Boolean,
    ): PairOverlapEvidence {
        val tail = tailWindow(outgoing)
        val head = headWindow(incoming)
        return PairOverlapEvidence(
            bothAnalyzed = bothAnalyzed,
            coarseDecline = coarseDecline,
            outgoingBpm = outgoing.bpm,
            incomingBpm = incoming.bpm,
            outgoingTailPercussionHigh = highRhythmicPercussion(outgoing, tail.first, tail.second),
            incomingHeadPercussionHigh = highRhythmicPercussion(incoming, head.first, head.second),
            outgoingTailVocalActive = activeVocals(outgoing, tail.first, tail.second),
            incomingHeadVocalActive = activeVocals(incoming, head.first, head.second),
        )
    }

    fun evaluate(evidence: PairOverlapEvidence): PairOverlapVerdict {
        val reasons = buildList {
            if (!evidence.bothAnalyzed) add(PairOverlapVerdict.UNANALYZED)
            if (evidence.coarseDecline) add(PairOverlapVerdict.COARSE_DECLINE)
            val delta = foldedTempoDelta(evidence.outgoingBpm, evidence.incomingBpm)
            if (delta > MAX_FOLDED_TEMPO_DELTA + 1e-6) add(PairOverlapVerdict.FOLDED_TEMPO)
            if (evidence.outgoingTailPercussionHigh && evidence.incomingHeadPercussionHigh) {
                add(PairOverlapVerdict.DUAL_PERCUSSION)
            }
            if (evidence.outgoingTailVocalActive && evidence.incomingHeadVocalActive) {
                add(PairOverlapVerdict.DUAL_VOCAL)
            }
        }
        return PairOverlapVerdict(
            reasons = reasons,
            foldedTempoDelta = foldedTempoDelta(evidence.outgoingBpm, evidence.incomingBpm),
        )
    }

    fun evaluate(
        outgoing: TrackAnalysis,
        incoming: TrackAnalysis,
        bothAnalyzed: Boolean,
        coarseDecline: Boolean,
    ): PairOverlapVerdict = evaluate(evidence(outgoing, incoming, bothAnalyzed, coarseDecline))
}

/**
 * vc110 last-resort non-native handover, used only when [PairOverlapSafetyPredicate]
 * forbids a unity-rate overlap **and** no native renderer could be constructed.
 *
 * The old path cut song A dead over 250 ms and dropped song B in at its own master
 * level, which is heard as a slam. This one rides the existing bounded-decline carve
 * ([FilterTransitionVariant.DECLINE]) over 2.5–4.0 s at the outgoing track's musical
 * end: the filters separate the bands, while complementary faders and the measured
 * p90 difference let the two sides meet at the same level. It is a fallback, not a preference: a native
 * session is always promoted when one exists.
 */
internal object MatchedLoudnessHandover {
    const val MIN_CROSSFADE_MS = 2_500L
    const val MAX_CROSSFADE_MS = 4_000L
    const val DEFAULT_CROSSFADE_MS = 3_000L
    const val MAX_TRIM_DB = 9f
    const val MODE = "Matched-Loudness Crossfade"
    const val MODE_FLAG = "matched_loudness_crossfade"
    const val SILENCE_DBFS = -45.0

    /** Engage and release a match over the outer quarters (at least 625 ms on a full ride). */
    private const val MATCH_EDGE_FRACTION = 0.25f

    /**
     * Level offset the incoming deck needs so both sides are heard at the same
     * loudness: `clamp(outgoingP90 - incomingP90, -9, +9) dB` (positive = incoming
     * is quieter than the outgoing master). Used by the faders and kept in the route evidence.
     */
    fun trimDb(outgoing: TrackAnalysis, incoming: TrackAnalysis): Float {
        val loudOut = p90Lufs(outgoing) ?: return 0f
        val loudIn = p90Lufs(incoming) ?: return 0f
        val delta = loudOut - loudIn
        if (!delta.isFinite()) return 0f
        return delta.coerceIn(-MAX_TRIM_DB.toDouble(), MAX_TRIM_DB.toDouble()).toFloat()
    }

    fun faderTrim(trimDb: Float, progress: Float, incoming: Boolean): Float {
        // Match to the quieter side: a fader attenuates, so no boost or peak overs are needed.
        val attenuationDb = if (incoming) trimDb else -trimDb
        if (attenuationDb >= 0f) return 1f
        val position = progress.coerceIn(0f, 1f)
        val edge = (min(position, 1f - position) / MATCH_EDGE_FRACTION).coerceAtMost(1f)
        val depth = edge * edge * (3f - 2f * edge)
        return 10.0.pow(attenuationDb * depth / 20.0).toFloat()
    }

    /** Level-driven crossfade length, clamped to what the outgoing track can still give. */
    fun crossfadeMs(outEndMs: Long, requestedMs: Long = DEFAULT_CROSSFADE_MS): Long =
        requestedMs.coerceIn(MIN_CROSSFADE_MS, MAX_CROSSFADE_MS)
            .coerceAtMost(outEndMs.coerceAtLeast(0L))
            .coerceAtLeast(0L)

    fun plan(
        outgoing: TrackAnalysis,
        incoming: TrackAnalysis,
        durationMs: Long,
        nextDurationMs: Long,
        reason: String,
        forbidReasons: List<String>,
        requestedCrossfadeMs: Long = DEFAULT_CROSSFADE_MS,
    ): NonNativeFallback {
        val outEndMs = musicalEndMs(outgoing, durationMs)
        val overlapMs = crossfadeMs(outEndMs, requestedCrossfadeMs)
        val startMs = (outEndMs - overlapMs).coerceAtLeast(0L)
        val inCueMs = firstMusicalOnsetMs(incoming, nextDurationMs)
        val trim = trimDb(outgoing, incoming)
        val transition = TransitionPlan(
            shouldStart = true,
            markerVisible = true,
            blocked = false,
            reason = "matched-loudness:$reason",
            transitionStart = startMs / 1000.0,
            transitionEnd = outEndMs / 1000.0,
            fadeSeconds = overlapMs / 1000.0,
            transitionStyle = TransitionStyle.DJ_FILTER,
            incomingCueTime = inCueMs / 1000.0,
            incomingPlaybackRate = 1.0,
            outgoingPlaybackRate = 1.0,
            bassSwap = false,
            filterSweep = 1.0,
            filterVariant = FilterTransitionVariant.DECLINE,
            beatSeconds = 0.0,
            phaseLock = false,
            transitionBeats = 0,
            policyReasons = listOf(
                MODE_FLAG,
                "overlapMs=$overlapMs",
                "loudnessTrimDb=${"%.2f".format(Locale.ROOT, trim)}",
            ) + forbidReasons,
            mixSummary = MODE,
        )
        return NonNativeFallback(
            plan = transition,
            overlapMs = overlapMs,
            startMs = startMs,
            outEndMs = outEndMs,
            inCueMs = inCueMs,
            beatSec = 0.0,
            matchedLoudnessCrossfade = true,
            mode = MODE,
            forbidReasons = forbidReasons,
            loudnessTrimDb = trim,
            simultaneousBeatOverlapMs = overlapMs,
        )
    }

    /** Measured p90 section loudness, or the level curve's own p90 when that is absent. */
    private fun p90Lufs(analysis: TrackAnalysis): Double? {
        analysis.loudSectionP90Lufs?.takeIf { it.isFinite() }?.let { return it.toDouble() }
        val curve = analysis.energyCurve.filter { it.energy.isFinite() }
        if (curve.size < 4) return null
        val dbfs = curve.any { it.energy < 0.0 }
        val values = curve.map { if (dbfs) it.energy else 20.0 * log10(it.energy.coerceAtLeast(1e-6)) }.sorted()
        return values[((values.size - 1) * 0.9).roundToInt().coerceIn(0, values.lastIndex)]
    }
}

internal data class NonNativeFallback(
    val plan: TransitionPlan,
    val overlapMs: Long,
    val startMs: Long,
    val outEndMs: Long,
    val inCueMs: Long,
    val beatSec: Double,
    val matchedLoudnessCrossfade: Boolean,
    val mode: String,
    val forbidReasons: List<String> = emptyList(),
    /** Level offset measured for the incoming deck; 0 when the pair could not be measured. */
    val loudnessTrimDb: Float = 0f,
    val simultaneousBeatOverlapMs: Long = overlapMs,
) {
    init {
        if (matchedLoudnessCrossfade) {
            // A track that ends sooner than the shortest musical crossfade can only be
            // given what it has; every other case must stay in the 2.5–4.0 s band.
            require(overlapMs in 0L..MatchedLoudnessHandover.MAX_CROSSFADE_MS) {
                "matched crossfade $overlapMs ms exceeds ${MatchedLoudnessHandover.MAX_CROSSFADE_MS}"
            }
            require(overlapMs >= MatchedLoudnessHandover.MIN_CROSSFADE_MS ||
                outEndMs < MatchedLoudnessHandover.MIN_CROSSFADE_MS) {
                "matched crossfade $overlapMs ms is shorter than ${MatchedLoudnessHandover.MIN_CROSSFADE_MS}"
            }
            require(plan.transitionStyle == TransitionStyle.DJ_FILTER)
            require(plan.filterVariant == FilterTransitionVariant.DECLINE && plan.filterSweep == 1.0)
            require(plan.incomingPlaybackRate == 1.0 && plan.outgoingPlaybackRate == 1.0)
            require(abs(loudnessTrimDb) <= MatchedLoudnessHandover.MAX_TRIM_DB + 1e-3f)
        }
    }
}

/**
 * Chooses the non-native plan. A predicate failure never returns [TransitionStyle.EQUAL_POWER]
 * at 1.0x for a grid that cannot be shared — it returns the [MatchedLoudnessHandover]
 * crossfade instead. A tempo-only miss that [BailFallbackHandler.selectClassicRecoveryPlan]
 * already resolves as a real [TransitionStyle.DJ_BLEND] stays on that blend.
 */
internal fun resolveNonNativeFallback(
    outgoing: TrackAnalysis,
    incoming: TrackAnalysis,
    bothAnalyzed: Boolean,
    coarseDecline: Boolean,
    recoveryRequired: Boolean,
    durationMs: Long,
    nextDurationMs: Long,
    failedPlan: TransitionPlanV1?,
    configuredFadeMs: Long,
    reason: String,
    crossfadeMs: Long = MatchedLoudnessHandover.DEFAULT_CROSSFADE_MS,
): NonNativeFallback {
    val verdict = PairOverlapSafetyPredicate.evaluate(outgoing, incoming, bothAnalyzed, coarseDecline)
    val classic = classicRecoveryFallback(
        outgoing, incoming, bothAnalyzed, coarseDecline, recoveryRequired,
        durationMs, failedPlan, configuredFadeMs, reason,
    )
    val beatmatchedBlend = classic.plan.transitionStyle == TransitionStyle.DJ_BLEND
    if (verdict.forbidsUnbeatmatchedOverlap && !(verdict.tempoOnly && beatmatchedBlend)) {
        return MatchedLoudnessHandover.plan(
            outgoing, incoming, durationMs, nextDurationMs, reason, verdict.reasons, crossfadeMs,
        )
    }
    return classic
}

private fun classicRecoveryFallback(
    outgoing: TrackAnalysis,
    incoming: TrackAnalysis,
    bothAnalyzed: Boolean,
    coarseDecline: Boolean,
    recoveryRequired: Boolean,
    durationMs: Long,
    failedPlan: TransitionPlanV1?,
    configuredFadeMs: Long,
    reason: String,
): NonNativeFallback {
    val fallbackSec = if (configuredFadeMs > 0L) configuredFadeMs / 1000.0 else DEFAULT_SMART_FALLBACK_SECONDS
    val outEndMs = failedPlan?.let { (it.frozenExitMs + it.overlapDurationMs).coerceIn(1_500L, durationMs.coerceAtLeast(1_500L)) }
        ?: (outgoing.contentEndTime.takeIf { it.isFinite() && it > 1.0 }?.times(1000.0))
            ?.roundToLong()?.coerceIn(1_500L, durationMs.coerceAtLeast(1_500L))
        ?: durationMs
    val rawFadeMs = failedPlan?.overlapDurationMs?.takeIf { it >= 1_200L }
        ?: (fallbackSec * 1000.0).roundToLong()
    val maxFadeForMode = if (failedPlan == null && recoveryRequired && coarseDecline) 4_000L else rawFadeMs
    val fadeMs = minOf(rawFadeMs, maxFadeForMode, (outEndMs - 500L).coerceAtLeast(1_200L)).coerceAtLeast(1_200L)
    val startMs = (outEndMs - fadeMs).coerceAtLeast(0L)
    val beatSec = outgoing.beatInterval.takeIf { it.isFinite() && it in 0.25..1.5 }
        ?: outgoing.bpm.takeIf { it.isFinite() && it > 40.0 }?.let { 60.0 / it }
        ?: 0.5
    val inCueMs = failedPlan?.frozenEntryMs
        ?: (incoming.mixInTime.takeIf { it.isFinite() && it >= 0.0 }?.times(1000.0))?.roundToLong()
        ?: 0L
    val plan = BailFallbackHandler.selectClassicRecoveryPlan(
        currentAnalysis = outgoing,
        nextAnalysis = incoming,
        bothAnalyzed = bothAnalyzed,
        coarseDecline = coarseDecline,
        recoveryRequired = recoveryRequired,
        startMs = startMs,
        outEndMs = outEndMs,
        fadeMs = fadeMs,
        inCueMs = inCueMs,
        beatSec = beatSec,
        reason = reason,
    )
    val unityOverlap = plan.transitionStyle == TransitionStyle.EQUAL_POWER &&
        plan.incomingPlaybackRate == 1.0 && plan.outgoingPlaybackRate == 1.0
    return NonNativeFallback(
        plan = plan,
        overlapMs = fadeMs,
        startMs = startMs,
        outEndMs = outEndMs,
        inCueMs = inCueMs,
        beatSec = beatSec,
        matchedLoudnessCrossfade = false,
        mode = if (unityOverlap) "classic-equal-power" else "classic",
        simultaneousBeatOverlapMs = fadeMs,
    )
}

private const val LINEAR_SILENCE = 0.005623413251903491 // 10^(-45/20)

internal fun musicalEndMs(analysis: TrackAnalysis, durationMs: Long): Long {
    val duration = durationMs.coerceAtLeast(0L)
    val durationSec = duration / 1000.0
    val contentEnd = analysis.contentEndTime.takeIf { it.isFinite() && it > 0.0 }?.coerceAtMost(durationSec)
    val curveEnd = lastAudibleSec(analysis.energyCurve)?.coerceAtMost(durationSec)
    val sec = when {
        contentEnd != null && curveEnd != null -> min(contentEnd, curveEnd)
        contentEnd != null -> contentEnd
        curveEnd != null -> curveEnd
        else -> durationSec
    }
    return (sec * 1000.0).roundToLong().coerceIn(0L, duration)
}

internal fun firstMusicalOnsetMs(analysis: TrackAnalysis, nextDurationMs: Long): Long {
    val sec = firstMusicalOnsetSec(analysis)
    val ms = (sec * 1000.0).roundToLong().coerceAtLeast(0L)
    return if (nextDurationMs > 0L) ms.coerceAtMost(nextDurationMs) else ms
}

private fun tailWindow(analysis: TrackAnalysis): Pair<Double, Double> {
    val end = analysis.contentEndTime.takeIf { it.isFinite() && it > 1.0 }
        ?: analysis.duration.takeIf { it.isFinite() && it > 1.0 }
        ?: return 0.0 to 0.0
    return (end - 8.0).coerceAtLeast(0.0) to end
}

private fun headWindow(analysis: TrackAnalysis): Pair<Double, Double> {
    val start = firstMusicalOnsetSec(analysis)
    return start to start + 8.0
}

private fun firstMusicalOnsetSec(analysis: TrackAnalysis): Double {
    val curveStart = firstAudibleSec(analysis.energyCurve)
    val markers = listOfNotNull(
        analysis.audibleStartTime?.takeIf { it.isFinite() && it >= 0.0 },
        analysis.pickupTime?.takeIf { it.isFinite() && it > 0.0 },
        analysis.mixInTime.takeIf { it.isFinite() && it > 0.0 },
        analysis.firstBeat.takeIf { it.isFinite() && it > 0.0 },
        curveStart,
    )
    if (curveStart != null) {
        val afterSilence = markers.filter { it + 1e-3 >= curveStart }
        return afterSilence.minOrNull() ?: curveStart
    }
    return markers.minOrNull() ?: 0.0
}

private fun lastAudibleSec(curve: List<EnergySample>): Double? {
    if (curve.isEmpty()) return null
    val dbfs = curve.any { it.energy.isFinite() && it.energy < 0.0 }
    var last: Double? = null
    for (sample in curve) {
        if (!sample.time.isFinite() || !sample.energy.isFinite()) continue
        val silent = if (dbfs) sample.energy < MatchedLoudnessHandover.SILENCE_DBFS else sample.energy < LINEAR_SILENCE
        if (!silent) last = sample.time
    }
    return last
}

private fun firstAudibleSec(curve: List<EnergySample>): Double? {
    if (curve.isEmpty()) return null
    val dbfs = curve.any { it.energy.isFinite() && it.energy < 0.0 }
    for (sample in curve.sortedBy { it.time }) {
        if (!sample.time.isFinite() || !sample.energy.isFinite()) continue
        val silent = if (dbfs) sample.energy < MatchedLoudnessHandover.SILENCE_DBFS else sample.energy < LINEAR_SILENCE
        if (!silent) return sample.time.coerceAtLeast(0.0)
    }
    return null
}

/**
 * High on both a loud low-band section and a rhythmic transient rate, so a sustained pad
 * does not count as double drums.
 */
internal fun highRhythmicPercussion(analysis: TrackAnalysis, fromSec: Double, untilSec: Double): Boolean {
    if (!fromSec.isFinite() || !untilSec.isFinite() || untilSec - fromSec < 0.5) return false
    val window = analysis.lowEnergyCurve
        .asSequence()
        .filter { it.time.isFinite() && it.energy.isFinite() && it.energy >= 0.0 && it.time >= fromSec && it.time <= untilSec }
        .sortedBy { it.time }
        .toList()
    if (window.size < 4) return false
    val mean = window.sumOf { it.energy } / window.size
    val peak = analysis.lowEnergyCurve.maxOf { sample ->
        if (sample.energy.isFinite() && sample.energy > 0.0) sample.energy else 0.0
    }
    if (mean <= 1e-4 || peak <= 1e-4 || mean / peak < 0.45) return false
    var transients = 0
    for (index in 1 until window.size) {
        val previous = window[index - 1].energy
        val current = window[index].energy
        if (current >= previous * 1.4 && current - previous >= mean * 0.35) transients++
    }
    val span = (window.last().time - window.first().time).coerceAtLeast(0.05)
    return transients / span >= 1.5
}

internal fun activeVocals(analysis: TrackAnalysis, fromSec: Double, untilSec: Double): Boolean {
    if (!fromSec.isFinite() || !untilSec.isFinite() || untilSec <= fromSec) return false
    val mean = vocalActivityBetween(analysis, fromSec, untilSec)
    if (mean != null) return mean >= VOCAL_ACTIVE_THRESHOLD
    val frames = analysis.vocalPresence50fps
    if (frames.isEmpty()) return false
    val start = (fromSec * 50.0).toInt().coerceIn(0, frames.lastIndex)
    val endExclusive = (untilSec * 50.0).toInt().coerceIn(start + 1, frames.size)
    if (endExclusive <= start) return false
    var sum = 0.0
    var count = 0
    for (index in start until endExclusive) {
        val value = frames[index].toDouble()
        if (!value.isFinite()) continue
        sum += value
        count++
    }
    return count > 0 && sum / count >= VOCAL_ACTIVE_THRESHOLD
}
