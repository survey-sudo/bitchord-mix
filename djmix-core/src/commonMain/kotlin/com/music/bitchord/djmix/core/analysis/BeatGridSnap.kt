package com.music.bitchord.djmix.core.analysis

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * vc108 Wave 1-C: pluggable beat-grid verifier slot.
 *
 * Production uses pinned `beat_this_final0_q8.onnx`. When that file is not
 * installed the analyzer keeps the `nirovi_int8.ort` grid. When the verifier
 * returns a trusted grid, the analyzer replaces beats, downbeats, BPM, and
 * confidence with it.
 */
interface BeatGridVerifier {
    /** Human-readable identity, e.g. the model file name. */
    val id: String

    /** True when the backing model is installed and loadable on this device. */
    fun isAvailable(): Boolean

    /** Verifies (and optionally refines) a candidate grid. Must never throw. */
    fun verify(request: BeatVerificationRequest): BeatVerificationResult

    /**
     * Drops any native session this verifier opened, so the analyzer's idle
     * reaper can return its memory. The next [verify] reopens lazily. Default
     * no-op for verifiers that hold no session.
     */
    fun release() {}

    companion object {
        /** Optional verifier weights, looked up next to the other analysis models. */
        const val DEFAULT_MODEL_FILE = "beat_this_final0_q8.onnx"
    }
}

/** Input to a [BeatGridVerifier]. Times are track-relative milliseconds. */
data class BeatVerificationRequest(
    val beatsMs: List<Long>,
    val downbeatsMs: List<Long>,
    val bpm: Double,
    val beatsPerBar: Int,
    val gridConfidence: Float,
    /** Mono PCM the verifier may run Beat This! on. Empty keeps a log-only no-op. */
    val pcmMono: FloatArray = FloatArray(0),
    val sampleRate: Int = 0,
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
    /** Downbeats taken from [adjustedBeatsMs] by index. Empty when the verifier did not correct the grid. */
    val adjustedDownbeatsMs: List<Long> = emptyList(),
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

    /**
     * 1 ms onset comb-search fit.
     *
     * Each bar searches beat intervals on a 1 ms grid near its original tempo.
     * Every correction remains within [SEARCH_WINDOW_MS] of its original beat;
     * missing onsets retain the neural grid rather than extrapolating a new clock.
     * Supplied downbeats retain their beat-index phase, including through silence.
     * Downbeats are beat-array indices (`index % beatsPerBar == downbeatPhase`).
     * They are never snapped on their own timestamps.
     */
    fun snapBeatsWithCombFit(
        beatsMs: List<Long>,
        pcm: FloatArray,
        sampleRate: Int,
        beatsPerBar: Int = 4,
        downbeatsMs: List<Long> = emptyList(),
    ): CombFitGrid {
        if (beatsMs.isEmpty()) return CombFitGrid(emptyList(), emptyList(), 0, emptyList())
        val meter = beatsPerBar.coerceIn(2, 12)
        if (beatsMs.size < 2 || pcm.isEmpty() || sampleRate <= 0) {
            return indexDownbeats(beatsMs, meter, emptyList(), hintedDownbeatsMs = downbeatsMs)
        }
        val onset = kickOnsetMs(pcm, sampleRate)
        if (onset.isEmpty() || onset.all { it <= 1e-8f }) {
            return indexDownbeats(beatsMs, meter, emptyList(), hintedDownbeatsMs = downbeatsMs)
        }
        val nominal = medianInterval(beatsMs).coerceIn(80.0, 1_500.0)
        val fitted = ArrayList<Long>(beatsMs.size)
        val barIntervals = ArrayList<Double>()
        var cursor = 0
        while (cursor < beatsMs.size) {
            val inBar = min(meter, beatsMs.size - cursor)
            if (inBar == 1) {
                fitted += snapMs(beatsMs[cursor], onset, SEARCH_WINDOW_MS)
                cursor += 1
                break
            }
            val originals = beatsMs.subList(cursor, cursor + inBar)
            val seed = medianInterval(originals).takeIf { it in 80.0..1_500.0 } ?: nominal
            val anchor = snapMs(originals.first(), onset, SEARCH_WINDOW_MS)
            val chosen = searchBarInterval(anchor, seed, originals, onset)
            for (k in 0 until inBar) {
                val original = originals[k]
                val predicted = anchor + (k * chosen).roundToLong()
                val candidate = snapMs(predicted, onset, 8L)
                // A comb score cannot turn an absent kick into timing evidence.
                fitted += if (abs(candidate - original) <= SEARCH_WINDOW_MS && onsetAt(onset, candidate) > 1e-8) {
                    candidate
                } else snapMs(original, onset, SEARCH_WINDOW_MS)
            }
            barIntervals += chosen
            cursor += inBar
        }
        val monotonic = enforceSpacing(fitted, beatsMs)
        val phase = phaseNearest(beatsMs, downbeatsMs, meter, -1)
        return indexDownbeats(monotonic, meter, barIntervals, onset,
            hintedDownbeatsMs = if (phase >= 0) monotonic.filterIndexed { index, _ -> index % meter == phase } else emptyList())
    }

    /**
     * Re-lock [beatsSec] onto separated drums+bass. Vocals and pads are not in
     * [drumsMono]/[bassMono], so the comb fit hears the kick and the bass transient.
     * Downbeats come back as indices of the refined beat array.
     */
    fun refineBeatsOnDrumsBass(
        beatsSec: List<Double>,
        downbeatsSec: List<Double>,
        drumsMono: FloatArray,
        bassMono: FloatArray,
        sampleRate: Int,
        beatsPerBar: Int = 4,
    ): CombFitGrid {
        val beatsMs = beatsSec.filter { it.isFinite() && it >= 0.0 }.map { (it * 1000.0).roundToLong() }
        val n = min(drumsMono.size, bassMono.size)
        if (beatsMs.size < 2 || n <= 0 || sampleRate <= 0) {
            return snapBeatsWithCombFit(beatsMs, FloatArray(0), sampleRate, beatsPerBar,
                downbeatsSec.filter { it.isFinite() }.map { (it * 1000.0).roundToLong() })
        }
        val mix = FloatArray(n) { index -> 0.72f * drumsMono[index] + 0.28f * bassMono[index] }
        val hinted = downbeatsSec.filter { it.isFinite() }.map { (it * 1000.0).roundToLong() }
        return snapBeatsWithCombFit(beatsMs, mix, sampleRate, beatsPerBar, hinted)
    }

    /** A stem window's beat zero need not be global beat zero. */
    fun globalDownbeatPhase(localPhase: Int, firstGlobalBeatIndex: Int, beatsPerBar: Int = 4): Int {
        val meter = beatsPerBar.coerceIn(2, 12)
        return ((localPhase + firstGlobalBeatIndex) % meter + meter) % meter
    }

    /** Onset strength at 1 ms resolution, low-passed under [KICK_BAND_HZ]. */
    internal fun kickOnsetMs(pcm: FloatArray, sampleRate: Int): FloatArray {
        if (pcm.isEmpty() || sampleRate <= 0) return FloatArray(0)
        val samplesPerMs = sampleRate / 1000.0
        val nMs = (pcm.size / samplesPerMs).toInt()
        if (nMs < 2) return FloatArray(0)
        val env = FloatArray(nMs)
        val alpha = Dsp.lowPassCoefficient(KICK_BAND_HZ, sampleRate.toDouble())
        var y = 0.0
        var sample = 0
        for (ms in 0 until nMs) {
            val end = ((ms + 1) * samplesPerMs).roundToInt().coerceAtMost(pcm.size)
            var acc = 0.0
            var count = 0
            while (sample < end) {
                y += alpha * (pcm[sample] - y)
                acc += y * y
                count++
                sample++
            }
            env[ms] = if (count > 0) sqrt(acc / count).toFloat() else 0f
        }
        val onset = FloatArray(nMs)
        for (ms in 1 until nMs) {
            val rise = env[ms] - env[ms - 1]
            if (rise > 0f) onset[ms] = rise
        }
        return onset
    }

    private fun searchBarInterval(anchorMs: Long, seedMs: Double, originals: List<Long>, onset: FloatArray): Double {
        val seed = seedMs.coerceIn(80.0, 1_500.0)
        val lo = (seed * 0.96).roundToInt()
        val hi = (seed * 1.04).roundToInt()
        var bestInterval = seed.roundToInt().coerceAtLeast(1)
        var best = 0.0
        for (interval in lo..hi) {
            if (interval <= 0) continue
            var score = 0.0
            var observations = 0
            for (k in originals.indices) {
                val at = anchorMs + k * interval.toLong()
                if (abs(at - originals[k]) > SEARCH_WINDOW_MS) continue
                val evidence = onsetAt(onset, at)
                score += evidence
                if (evidence > 1e-8) observations++
            }
            // The common anchor alone says nothing about the interval. Equal
            // evidence chooses the original tempo, never the shortest candidate.
            if (observations >= 2 && (score > best + 1e-8 ||
                    abs(score - best) <= 1e-8 && abs(interval - seed) < abs(bestInterval - seed))) {
                best = score
                bestInterval = interval
            }
        }
        return bestInterval.toDouble()
    }

    private fun snapMs(beatMs: Long, onset: FloatArray, windowMs: Long): Long {
        if (beatMs < 0) return beatMs
        val from = (beatMs - windowMs).coerceAtLeast(0L)
        val until = beatMs + windowMs
        var bestAt = beatMs
        var best = 0.0
        var ms = from
        while (ms <= until) {
            val value = onsetAt(onset, ms)
            if (value > best || value == best && abs(ms - beatMs) < abs(bestAt - beatMs)) {
                best = value
                bestAt = ms
            }
            ms++
        }
        return if (best <= 1e-8) beatMs else bestAt
    }

    private fun onsetAt(onset: FloatArray, ms: Long): Double {
        val index = ms.toInt()
        if (index !in onset.indices) return 0.0
        return onset[index].toDouble()
    }

    private fun medianInterval(beatsMs: List<Long>): Double {
        val gaps = beatsMs.zipWithNext { left, right -> (right - left).toDouble() }.filter { it > 1.0 }.sorted()
        if (gaps.isEmpty()) return 500.0
        return gaps[gaps.size / 2]
    }

    private fun enforceSpacing(fitted: List<Long>, original: List<Long>): List<Long> {
        if (fitted.isEmpty()) return fitted
        val out = fitted.toLongArray()
        val minSpacing = 60L
        for (i in 1 until out.size) {
            if (out[i] - out[i - 1] < minSpacing) out[i] = original.getOrElse(i) { out[i - 1] + minSpacing }
        }
        return out.toList()
    }

    private fun indexDownbeats(
        beatsMs: List<Long>,
        meter: Int,
        barIntervals: List<Double>,
        onset: FloatArray = FloatArray(0),
        hintedDownbeatsMs: List<Long> = emptyList(),
    ): CombFitGrid {
        val hintedPhase = phaseNearest(beatsMs, hintedDownbeatsMs, meter, -1)
        val phase = if (hintedPhase >= 0) hintedPhase else if (onset.isEmpty() || beatsMs.isEmpty()) {
            0
        } else {
            var bestPhase = 0
            var best = Double.NEGATIVE_INFINITY
            for (candidate in 0 until meter) {
                var score = 0.0
                var count = 0
                var index = candidate
                while (index < beatsMs.size) {
                    score += onsetAt(onset, beatsMs[index])
                    count++
                    index += meter
                }
                score /= count.coerceAtLeast(1)
                if (score > best) {
                    best = score
                    bestPhase = candidate
                }
            }
            bestPhase
        }
        return CombFitGrid(
            beatsMs = beatsMs,
            downbeatsMs = if (hintedPhase < 0 && onset.isEmpty()) emptyList()
                else beatsMs.filterIndexed { index, _ -> index % meter == phase },
            downbeatPhase = phase,
            barBeatIntervalsMs = barIntervals,
        )
    }

    private fun phaseNearest(beatsMs: List<Long>, downbeatsMs: List<Long>, meter: Int, fallback: Int): Int {
        if (beatsMs.isEmpty() || downbeatsMs.isEmpty()) return fallback
        val votes = IntArray(meter)
        for (down in downbeatsMs) {
            var bestIndex = 0
            var bestDist = Long.MAX_VALUE
            for (index in beatsMs.indices) {
                val dist = abs(beatsMs[index] - down)
                if (dist < bestDist) {
                    bestDist = dist
                    bestIndex = index
                }
            }
            if (bestDist <= SEARCH_WINDOW_MS) votes[bestIndex % meter]++
        }
        val winner = votes.indices.maxByOrNull { votes[it] } ?: return fallback
        return if (votes[winner] == 0) fallback else winner
    }
}

/**
 * Beat grid after a 1 ms comb fit.
 * [downbeatsMs] are values of [beatsMs] selected by [downbeatPhase], never an independent snap.
 */
data class CombFitGrid(
    val beatsMs: List<Long>,
    val downbeatsMs: List<Long>,
    val downbeatPhase: Int,
    val barBeatIntervalsMs: List<Double>,
)
