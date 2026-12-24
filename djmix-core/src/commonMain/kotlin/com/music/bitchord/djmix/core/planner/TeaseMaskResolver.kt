package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.analysis.PerBeatFeatures
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.TeaseMask
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.math.abs
import kotlin.math.sqrt

/** Pure mask choice for a craft blend's tease: why B must be thinned while A still plays. */
object TeaseMaskResolver {
    /** Same scale as PerBeatFeatures' clash test (minor 2nd 1.0, tritone .50, major 2nd .45). */
    private const val ROUGHNESS_THRESHOLD = .30
    private const val GROOVE_CLASH_THRESHOLD = .38
    /** Same active-voice evidence the ranker and verifier count: a lyric span, or presence at .42. */
    private const val VOCAL_ACTIVE = .42f
    private const val VOCAL_CLASH_MAX_SEC = 1.2
    private const val VOCAL_STEP_MS = 20.0

    fun resolve(out: TrackAnalysisV3, incoming: TrackAnalysisV3, plan: TransitionPlanV1): TeaseMask {
        if (plan.overlapDurationMs <= 0L) return TeaseMask()
        return TeaseMask(
            keyClash = keyClash(out, incoming, plan),
            grooveClash = grooveClash(out.craft, incoming.craft),
            vocalClash = vocalClash(out, incoming, plan),
        )
    }

    private fun keyClash(out: TrackAnalysisV3, incoming: TrackAnalysisV3, plan: TransitionPlanV1): Boolean {
        val roughness = overlapRoughness(out, incoming, plan)
        val outKey = CamelotKey.parse(out.keyCamelot)
        val inKey = CamelotKey.parse(incoming.keyCamelot)
        val lowConfidence = out.keyConfidence < CamelotKey.MIN_KEY_CONFIDENCE ||
            incoming.keyConfidence < CamelotKey.MIN_KEY_CONFIDENCE
        return when {
            // Uniform chroma scores 0.40 on this interval scale. Without reliable keys,
            // require at least tritone-level evidence rather than masking broadband audio.
            lowConfidence -> roughness != null && roughness >= .50
            outKey == null || inKey == null -> false // unknown key is never a clash
            else -> outKey.circularDistance(inKey) >= 2 && roughness != null && roughness >= ROUGHNESS_THRESHOLD
        }
    }

    /** Mean harmonic roughness over the overlap, from per-beat chroma when present, else bar/stem chroma. */
    private fun overlapRoughness(out: TrackAnalysisV3, incoming: TrackAnalysisV3, plan: TransitionPlanV1): Double? {
        val outBeats = out.perBeatChroma
        val inBeats = incoming.perBeatChroma
        if (outBeats.isNotEmpty() && inBeats.isNotEmpty()) {
            val duration = plan.overlapDurationMs.toDouble()
            var sum = 0.0
            var count = 0
            var t = 0.0
            while (t < duration) {
                val a = outBeats.getOrNull(out.beatIndexAt(plan.outgoingRhythmAt(t)))
                val b = inBeats.getOrNull(incoming.beatIndexAt(plan.incomingAt(t)))
                if (a != null && b != null && a.size == 12 && b.size == 12 && a.any { it > 0f } && b.any { it > 0f }) {
                    val pa = plan.outgoingPitchSemitones
                    val pb = plan.incomingPitchSemitones
                    val ca = FloatArray(12) { a[(it - pa + 12) % 12] }
                    val cb = FloatArray(12) { b[(it - pb + 12) % 12] }
                    sum += PerBeatFeatures.computeWindowHarmonicConsonance(ca, cb).roughness
                    count++
                }
                t += 250.0
            }
            if (count > 0) return sum / count
        }
        val outBar = TrackSignalOps.barDurationMs(out)
        val inBar = TrackSignalOps.barDurationMs(incoming)
        if (outBar <= 0L || inBar <= 0L) return null
        val bars = ((plan.overlapDurationMs + outBar - 1) / outBar).toInt().coerceIn(1, 16)
        val harmony = TrackSignalOps.localOverlapHarmony(
            out, incoming, plan.frozenExitMs, plan.frozenEntryMs, bars, outBar, inBar,
        ) ?: return null
        // localOverlapHarmony returns harmony01(consonance) in 0..1; roughness is its complement.
        return (1.0 - harmony).coerceIn(0.0, 1.0)
    }

    private fun grooveClash(out: CraftFeaturesV1?, incoming: CraftFeaturesV1?): Boolean {
        val a = out ?: return false
        val b = incoming ?: return false
        val ha = a.hats16
        val hb = b.hats16
        if (ha.isEmpty() || hb.isEmpty()) return false
        val n = minOf(ha.size, hb.size)
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in 0 until n) {
            val x = ha[i].toDouble()
            val y = hb[i].toDouble()
            if (!x.isFinite() || !y.isFinite()) return false
            dot += x * y
            normA += x * x
            normB += y * y
        }
        if (normA <= 1e-12 || normB <= 1e-12) return false
        val cosine = (dot / sqrt(normA * normB)).coerceIn(-1.0, 1.0)
        val swing = abs(a.swing.toDouble() - b.swing.toDouble())
        val g = .7 * (1.0 - cosine) + .3 * minOf(1.0, swing / .10)
        return g >= GROOVE_CLASH_THRESHOLD
    }

    private fun vocalClash(out: TrackAnalysisV3, incoming: TrackAnalysisV3, plan: TransitionPlanV1): Boolean {
        val duration = plan.overlapDurationMs.toDouble()
        if (duration <= 0.0 || out.vocalPresence50fps.isEmpty() || incoming.vocalPresence50fps.isEmpty()) return false
        var bothSec = 0.0
        var t = 0.0
        while (t < duration) {
            val aPos = plan.outgoingRhythmAt(t)
            val bPos = plan.incomingAt(t)
            // A lyric span counts as singing, exactly as in the mix-clock and verifier
            // evidence: presence-only counting missed overlaps both of those charge for,
            // so the Tier-2 dip the spec prescribes never fired on them.
            val a = if (out.lyricSpans.any { it.contains(aPos) }) 1f
                else TrackSignalOps.vocalAtMs(out, aPos) ?: 0f
            val b = if (incoming.lyricSpans.any { it.contains(bPos) }) 1f
                else TrackSignalOps.vocalAtMs(incoming, bPos) ?: 0f
            // Alternating phrases never put both voices in the same frame/window.
            if (a > VOCAL_ACTIVE && b > VOCAL_ACTIVE) bothSec += VOCAL_STEP_MS / 1000.0
            t += VOCAL_STEP_MS
        }
        return bothSec > VOCAL_CLASH_MAX_SEC
    }
}
