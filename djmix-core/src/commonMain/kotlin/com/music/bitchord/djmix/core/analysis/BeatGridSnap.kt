package com.music.bitchord.djmix.core.analysis

import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * vc108 Wave 1-C: pluggable beat-grid verifier slot.
 *
 * The optional `beat_this_small0.onnx` model is not bundled: when it is not
 * installed on disk the analyzer keeps the already-verified `nirovi_int8.ort`
 * grid untouched (graceful fallback), and this interface is simply not
 * consulted. An adapter that can run the model implements [verify].
 */
interface BeatGridVerifier {
    /** Human-readable identity, e.g. the model file name. */
    val id: String

    /** True when the backing model is installed and loadable on this device. */
    fun isAvailable(): Boolean

    /** Verifies (and optionally refines) a candidate grid. Must never throw. */
    fun verify(request: BeatVerificationRequest): BeatVerificationResult

    companion object {
        /** Optional verifier weights, looked up next to the other analysis models. */
        const val DEFAULT_MODEL_FILE = "beat_this_small0.onnx"
    }
}

/** Input to a [BeatGridVerifier]. Times are track-relative milliseconds. */
data class BeatVerificationRequest(
    val beatsMs: List<Long>,
    val downbeatsMs: List<Long>,
    val bpm: Double,
    val beatsPerBar: Int,
    val gridConfidence: Float,
)

/**
 * Verifier verdict. A verifier that only confirms the grid returns
 * [trusted] and the input confidence; one that had to correct it may return
 * [adjustedBeatsMs] / [adjustedBpm], which the analyzer adopts only when the
 * result is [trusted] and non-empty.
 */
data class BeatVerificationResult(
    val trusted: Boolean,
    val confidence: Float,
    val adjustedBpm: Double? = null,
    val adjustedBeatsMs: List<Long> = emptyList(),
    val note: String = "",
)

/**
 * vc108 Wave 1-C: kick-transient micro-snap and verifier-invocation policy.
 *
 * The grid the beat model produces is musically right but sits a few
 * milliseconds off the audible kick. [snapBeatsToKickOnsets] refines each
 * timestamp to the local `< 150 Hz` onset energy peak inside a bounded
 * `±25 ms` window: the grid keeps its beat assignment (it can never jump a
 * beat) and only tightens to the transient.
 */
object BeatGridSnap {

    /** Bounded search window around each tracked beat. */
    const val SEARCH_WINDOW_MS = 25L

    /** Post-snap accuracy the refinement is expected to reach. */
    const val SNAP_TOLERANCE_MS = 2L

    /** Kick/bass transient band. */
    const val KICK_BAND_HZ = 150.0

    /** Below this grid confidence the optional verifier is consulted. */
    const val VERIFIER_CONFIDENCE_GATE = 0.85f

    /** Frame for the energy envelope: ~0.7 ms at 44.1 kHz. */
    private const val ENVELOPE_FRAME_SAMPLES = 32

    /** Extra pre-roll so the one-pole low-pass is warm when the window starts. */
    private const val FILTER_WARMUP_MS = 8L

    /** Frames (~4.4 ms at 44.1 kHz) assumed to precede the transient. */
    private const val PRE_FRAMES = 6

    /**
     * Snaps each beat to the strongest low-band energy rise within
     * [SEARCH_WINDOW_MS] of it. Beats with no transient evidence, or whose
     * snap would cross a neighbouring beat, keep their original timestamp.
     * Output is sorted and deduplicated.
     */
    fun snapBeatsToKickOnsets(beatsMs: List<Long>, pcm: FloatArray, sampleRate: Int): List<Long> {
        if (beatsMs.isEmpty() || pcm.isEmpty() || sampleRate <= 0) return beatsMs
        val snapped = LongArray(beatsMs.size)
        for ((index, beatMs) in beatsMs.withIndex()) {
            snapped[index] = snapOne(beatMs, pcm, sampleRate) ?: beatMs
        }
        // Never let a snap reorder or collapse the grid.
        val minSpacingMs = 60L
        for (i in 1 until snapped.size) {
            if (snapped[i] - snapped[i - 1] < minSpacingMs) snapped[i] = beatsMs[i]
        }
        for (i in snapped.size - 2 downTo 0) {
            if (snapped[i + 1] - snapped[i] < minSpacingMs) snapped[i] = beatsMs[i]
        }
        return snapped.distinct().sorted()
    }

    /** One beat's snap target, or null when there is no defensible transient. */
    private fun snapOne(beatMs: Long, pcm: FloatArray, sampleRate: Int): Long? {
        if (beatMs < 0) return null
        val samplesPerMs = sampleRate / 1000.0
        if (samplesPerMs <= 0.0) return null
        val windowStartMs = beatMs - SEARCH_WINDOW_MS
        val windowEndMs = beatMs + SEARCH_WINDOW_MS
        val filterFrom = ((windowStartMs - FILTER_WARMUP_MS).coerceAtLeast(0L) * samplesPerMs).roundToLong().toInt()
        val from = (windowStartMs.coerceAtLeast(0L) * samplesPerMs).roundToLong().toInt()
        val until = (windowEndMs * samplesPerMs).roundToLong().toInt().coerceAtMost(pcm.size)
        if (from >= pcm.size || until <= from) return null
        val frameCount = (until - from) / ENVELOPE_FRAME_SAMPLES
        if (frameCount < PRE_FRAMES * 2) return null

        val alpha = Dsp.lowPassCoefficient(KICK_BAND_HZ, sampleRate.toDouble())
        var y = 0.0
        for (i in filterFrom until from) {
            y += alpha * (pcm[i] - y)
        }
        val envelope = DoubleArray(frameCount)
        for (frame in 0 until frameCount) {
            var acc = 0.0
            val start = from + frame * ENVELOPE_FRAME_SAMPLES
            for (i in start until start + ENVELOPE_FRAME_SAMPLES) {
                y += alpha * (pcm[i] - y)
                acc += y * y
            }
            envelope[frame] = sqrt(acc / ENVELOPE_FRAME_SAMPLES)
        }

        // An attack is an energy jump *inside* the window: the frames before the
        // beat hold clearly less low-band energy than the frames after it. A
        // sustained bass or tone has no step and leaves the beat untouched.
        var preSum = 0.0
        for (frame in 0 until PRE_FRAMES.coerceAtMost(frameCount)) preSum += envelope[frame]
        val preLevel = preSum / PRE_FRAMES.coerceAtMost(frameCount)
        var postSum = 0.0
        var postCount = 0
        for (frame in PRE_FRAMES until frameCount) {
            postSum += envelope[frame]
            postCount++
        }
        val postLevel = if (postCount > 0) postSum / postCount else 0.0
        if (postLevel < 1e-4 || postLevel < 1.8 * preLevel) return null

        // The transient starts where the envelope first leaves the pre-attack
        // floor, a small fraction of the way toward the window's peak.
        var peak = 0.0
        for (frame in PRE_FRAMES until frameCount) if (envelope[frame] > peak) peak = envelope[frame]
        val threshold = preLevel + 0.12 * (peak - preLevel)
        var onsetFrame = -1
        for (frame in PRE_FRAMES until frameCount) {
            if (envelope[frame] >= threshold) {
                onsetFrame = frame
                break
            }
        }
        if (onsetFrame < 0) return null
        val frameMs = 1000.0 * ENVELOPE_FRAME_SAMPLES / sampleRate
        val snappedMs = from / samplesPerMs + onsetFrame * frameMs
        if (abs(snappedMs - beatMs) > SEARCH_WINDOW_MS) return null
        return snappedMs.roundToLong()
    }

    /**
     * Tempo ambiguity gate: half-/double-time pulse conflicts (the model could
     * have locked to 2/3 or 3/2 of the real pulse) show up as a tempo outside
     * the range where a single pulse is unambiguous, or a beat count per bar
     * outside the supported meters.
     */
    fun hasTempoAmbiguity(bpm: Double, beatsPerBar: Int = 4): Boolean {
        if (!bpm.isFinite() || bpm <= 0.0) return true
        if (beatsPerBar !in 2..12) return true
        return bpm < 70.0 || bpm > 180.0
    }

    /** True when the grid is weak enough, or ambiguous enough, to warrant the optional verifier. */
    fun shouldConsultVerifier(gridConfidence: Double, bpm: Double, beatsPerBar: Int = 4): Boolean =
        gridConfidence < VERIFIER_CONFIDENCE_GATE || hasTempoAmbiguity(bpm, beatsPerBar)
}
