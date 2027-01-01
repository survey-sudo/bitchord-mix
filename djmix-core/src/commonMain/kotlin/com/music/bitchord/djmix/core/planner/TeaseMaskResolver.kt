package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.analysis.PerBeatFeatures
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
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
    // Spec Stage 3: G_AB = .7*(1-cos) + .3*min(1, |swingA-swingB|/.15). The .10 divisor this
    // replaced was born undocumented in the first craft commit (6ea05f127) beside otherwise
    // spec-exact constants; aligning to .15 stops moderate swing differences alone from
    // pushing borderline groove pairs over the clash threshold.
    private const val GROOVE_SWING_DIVISOR = .15
    private const val VOCAL_ACTIVE = .45f
    private const val VOCAL_CLASH_MAX_SEC = 1.2
    private const val VOCAL_CLEAN_MAX_SEC = .8
    private const val VOCAL_TRADE_MIN_EACH_SEC = 2.0
    private const val VOCAL_STEP_MS = 20.0

    /** [outSung]/[inSung] are the known sung lines; the ranker charges voices over voices by them too. */
    fun resolve(
        out: TrackAnalysisV3,
        incoming: TrackAnalysisV3,
        plan: TransitionPlanV1,
        outSung: List<LyricPhraseSpan> = emptyList(),
        inSung: List<LyricPhraseSpan> = emptyList(),
    ): TeaseMask {
        if (plan.overlapDurationMs <= 0L) return TeaseMask()
        val vocal = vocalTiers(out, incoming, plan, outSung, inSung)
        return TeaseMask(
            keyClash = keyClash(out, incoming, plan),
            grooveClash = grooveClash(out.craft, incoming.craft),
            vocalClash = vocal.first,
            vocalTrading = vocal.second,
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
        val g = .7 * (1.0 - cosine) + .3 * minOf(1.0, swing / GROOVE_SWING_DIVISOR)
        return g >= GROOVE_CLASH_THRESHOLD
    }

    /** Spec three-tier vocal policy: (submerged, trading) from one pass over the overlap. */
    private fun vocalTiers(
        out: TrackAnalysisV3,
        incoming: TrackAnalysisV3,
        plan: TransitionPlanV1,
        outSung: List<LyricPhraseSpan>,
        inSung: List<LyricPhraseSpan>,
    ): Pair<Boolean, Boolean> {
        val duration = plan.overlapDurationMs.toDouble()
        if (duration <= 0.0 || out.vocalPresence50fps.isEmpty() && outSung.isEmpty() ||
            incoming.vocalPresence50fps.isEmpty() && inSung.isEmpty()
        ) return false to false
        var bothSec = 0.0
        var outSec = 0.0
        var inSec = 0.0
        var bothSingSec = 0.0
        var outSingSec = 0.0
        var inSingSec = 0.0
        var t = 0.0
        while (t < duration) {
            val a = voiceAt(out, outSung, plan.outgoingRhythmAt(t))
            val b = voiceAt(incoming, inSung, plan.incomingAt(t))
            val step = VOCAL_STEP_MS / 1000.0
            if (a >= MusicalEventAlignment.VOCAL_SINGING) outSingSec += step
            if (b >= MusicalEventAlignment.VOCAL_SINGING) inSingSec += step
            if (a >= MusicalEventAlignment.VOCAL_SINGING && b >= MusicalEventAlignment.VOCAL_SINGING) bothSingSec += step
            if (a > VOCAL_ACTIVE) outSec += step
            if (b > VOCAL_ACTIVE) inSec += step
            // Alternating phrases never put both voices in the same frame/window.
            if (a > VOCAL_ACTIVE && b > VOCAL_ACTIVE) bothSec += step
            t += VOCAL_STEP_MS
        }
        val submerged = bothSec > VOCAL_CLASH_MAX_SEC
        val trading = !submerged && bothSingSec > VOCAL_CLEAN_MAX_SEC &&
            outSingSec >= VOCAL_TRADE_MIN_EACH_SEC && inSingSec >= VOCAL_TRADE_MIN_EACH_SEC
        return submerged to trading
    }

    /** The detector misses much of a soft or processed voice; a known sung word counts as singing. */
    private fun voiceAt(track: TrackAnalysisV3, sung: List<LyricPhraseSpan>, atMs: Long): Float {
        val heard = TrackSignalOps.vocalAtMs(track, atMs) ?: 0f
        return if (heard < MusicalEventAlignment.VOCAL_SINGING && sung.any { atMs >= it.startMs && atMs < it.endMs }) 1f else heard
    }
}
