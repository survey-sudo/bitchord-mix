package com.music.bitchord.playback.loopmix

import com.music.bitchord.playback.smart.LoopMix
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Audio-domain micro-alignment of the two decks' actual low-frequency kick onsets.
 *
 * `BeatTracker` grid timestamps carry a few tens of milliseconds of phase jitter relative to the
 * true kick attack. Both decks are mapped to the mix from those grids, so a beat-matched
 * transition can still flam by 20-35 ms even at 0.00% BPM difference. This object measures the
 * residual offset from the decoded PCM itself and returns the source-space shift that the
 * incoming deck must read *later* in order to bring its kick earlier in mix time.
 *
 * Pure commonMain: no platform, JNI or allocation-heavy dependencies. At most ~48k decimated
 * samples (8 s at 6 kHz) and a few small DoubleArrays are held at once.
 */
object AudioKickPhaseAligner {
    /** Analysis timeline. 12 samples = 2 ms, which gives the +/-45 ms search 22 hops per side. */
    private const val ANALYSIS_RATE = 6000.0
    private const val MIN_OVERLAP_SEC = 0.8
    private const val MAX_ANALYSIS_SEC = 8.0
    private const val LOWPASS_HZ = 150.0
    private const val ENV_WINDOW = 12 // 2 ms RMS window
    private const val ENV_HOP = 12 // 2 ms hop
    private const val HOP_SEC = ENV_HOP / ANALYSIS_RATE
    private const val BASELINE_HOPS = 125 // 250 ms at 2 ms per hop
    private const val MAX_LAG_HOPS = 22 // +/-44 ms; parabolic peak stays inside +/-45 ms
    private const val MIN_LAG_SEC = 0.002
    private const val MAX_LAG_SEC = 0.045
    private const val MIN_PEAK_CORR = 0.08
    private const val PEAK_TO_MEAN_RATIO = 1.45
    private const val MIN_ONSET_L2 = 1e-6
    private const val MIN_ONSET_RMS = 1e-4
    /** The renderer's incoming fade is 25 ms; never let a shifted handover eat into it. */
    private const val TAIL_MARGIN_SEC = 0.025 + 0.005

    /**
     * Positive result means the incoming deck reads LATER in its source buffer, which moves its
     * audible kick EARLIER in mix time. Sign convention:
     *   corr(lag) = sum_t onsetOut[t] * onsetIn[t + lag].
     * If the incoming kick is 26 ms late, onsetIn[t + 26 ms] matches onsetOut[t], so the peak is
     * at +26 ms and adding +26 ms to every incoming knot drives the residual to zero.
     */
    fun measureOffsetSec(
        out: LoopRegion,
        inn: LoopRegion,
        knots: DeckKnots,
        overlapSec: Double,
        sampleRate: Int,
    ): Double {
        if (sampleRate <= 0 || !overlapSec.isFinite() || overlapSec < MIN_OVERLAP_SEC) return 0.0
        if (knots.outFrames.size < 2 || knots.inFrames.size < 2 ||
            knots.outFrames.size != knots.outPositionsSec.size ||
            knots.inFrames.size != knots.inPositionsSec.size
        ) return 0.0
        if (out.left.isEmpty() || out.right.isEmpty() || inn.left.isEmpty() || inn.right.isEmpty()) return 0.0
        if (out.left.size != out.right.size || inn.left.size != inn.right.size) return 0.0

        val durationSec = minOf(overlapSec, MAX_ANALYSIS_SEC)
        val count = (durationSec * ANALYSIS_RATE).toInt()
        if (count < BASELINE_HOPS + ENV_WINDOW) return 0.0

        val outSignal = DoubleArray(count)
        val inSignal = DoubleArray(count)
        for (j in 0 until count) {
            val mixSec = j / ANALYSIS_RATE
            val outSource = PlaybackGeometryQualification.knotSourceAt(
                knots.outFrames, knots.outPositionsSec, mixSec, sampleRate,
            ) ?: continue
            val inSource = PlaybackGeometryQualification.knotSourceAt(
                knots.inFrames, knots.inPositionsSec, mixSec, sampleRate,
            ) ?: continue
            val a = monoAt(out, outSource, sampleRate) ?: continue
            val b = monoAt(inn, inSource, sampleRate) ?: continue
            outSignal[j] = a
            inSignal[j] = b
        }

        // Identical zero-phase low-pass on both decks: any residual IIR group delay is common and
        // therefore cancels in the cross-correlation.
        val lpOut = lowPassFiltFilt(outSignal)
        val lpIn = lowPassFiltFilt(inSignal)

        val onsetOut = onsetEnvelope(lpOut) ?: return 0.0
        val onsetIn = onsetEnvelope(lpIn) ?: return 0.0

        // Zero-mean Pearson correlation removes the positive-envelope DC floor (~0.20 on real
        // 150 Hz kicks) so genuine kick alignment peaks stand out cleanly above random noise.
        var meanOut = 0.0
        for (v in onsetOut) meanOut += v
        meanOut /= onsetOut.size
        var meanIn = 0.0
        for (v in onsetIn) meanIn += v
        meanIn /= onsetIn.size
        val zOut = DoubleArray(onsetOut.size) { onsetOut[it] - meanOut }
        val zIn = DoubleArray(onsetIn.size) { onsetIn[it] - meanIn }

        var bestLag = 0
        var bestNorm = Double.NEGATIVE_INFINITY
        val norms = DoubleArray(2 * MAX_LAG_HOPS + 1)
        val raw = DoubleArray(norms.size)
        for (lag in -MAX_LAG_HOPS..MAX_LAG_HOPS) {
            var sumAB = 0.0
            var sumA2 = 0.0
            var sumB2 = 0.0
            var hits = 0
            val from = maxOf(0, -lag)
            val to = minOf(zOut.size, zIn.size - lag)
            for (h in from until to) {
                val a = zOut[h]
                val b = zIn[h + lag]
                sumAB += a * b
                sumA2 += a * a
                sumB2 += b * b
                hits++
            }
            val norm = if (hits > 0 && sumA2 > 0.0 && sumB2 > 0.0) {
                sumAB / sqrt(sumA2 * sumB2)
            } else 0.0
            norms[lag + MAX_LAG_HOPS] = norm
            raw[lag + MAX_LAG_HOPS] = sumAB
            if (norm > bestNorm) {
                bestNorm = norm
                bestLag = lag
            }
        }
        if (bestNorm < MIN_PEAK_CORR) return 0.0

        var positiveSum = 0.0
        var positiveCount = 0
        for (v in norms) {
            if (v > 0.0) {
                positiveSum += v
                positiveCount++
            }
        }
        val meanPositive = if (positiveCount > 0) positiveSum / positiveCount else 0.0
        if (meanPositive <= 0.0 || bestNorm < PEAK_TO_MEAN_RATIO * meanPositive) return 0.0
        // A flat or silent signal can produce a single noise spike; raw energy must be real too.
        if (raw[bestLag + MAX_LAG_HOPS] <= 0.0) return 0.0

        val peakIdx = bestLag + MAX_LAG_HOPS
        val refinedLag = if (peakIdx > 0 && peakIdx < norms.lastIndex) {
            val left = norms[peakIdx - 1]
            val right = norms[peakIdx + 1]
            val denom = left - 2.0 * bestNorm + right
            if (denom < -1e-12) {
                val delta = (0.5 * (left - right) / denom).coerceIn(-1.0, 1.0)
                bestLag + delta
            } else bestLag.toDouble()
        } else bestLag.toDouble()

        val lagSec = (refinedLag * HOP_SEC).coerceIn(-MAX_LAG_SEC, MAX_LAG_SEC)
        return if (abs(lagSec) in MIN_LAG_SEC..MAX_LAG_SEC) lagSec else 0.0
    }

    /**
     * Gate-guarded caller: returns the safe source-space shift for the incoming knots, or 0.0.
     *
     * The frozen contract pins the first inbound knot (and any declared hold) to
     * `frozenEntryMs` with a half-sample tolerance, so the shift is applied only from the first
     * advancing knot onward. Every later knot then reads `shift` later, which is exactly the
     * audio-domain phase correction; the first knot/initial hold keep their executable identity.
     */
    fun alignIncomingKnots(
        plan: LoopMix.Plan,
        clock: LoopMix.Clock,
        knots: DeckKnots,
        out: LoopRegion,
        inn: LoopRegion,
        sampleRate: Int,
    ): Double {
        // A crown (inLoops) pins the exact loop start; an OUT-only loop does not constrain the
        // incoming straight deck, so beat-matched LOOP recipes still get kick-phase alignment.
        if (plan.handoff != null || plan.inLoops) return 0.0
        val outBeat = plan.out.beatSec
        if (!outBeat.isFinite() || outBeat <= 0.0) return 0.0
        // Only a genuinely rate-one (unstretched) incoming deck at a different tempo is
        // unbeatmatched. A stretched/tracked knot map is beat-matched even when the plan still
        // declares nativeIncoming, so let the audio correlation decide in that case.
        if (plan.nativeIncoming && knots.inGridSource == GridSource.RATE_ONE) {
            val inBeat = plan.inn.beatSec
            if (!inBeat.isFinite() || abs(outBeat - inBeat) / outBeat > 0.005) return 0.0
        }
        if (sampleRate <= 0) return 0.0
        val overlapSec = minOf(clock.releaseAt, clock.elementAt)
        val rawShift = measureOffsetSec(out, inn, knots, overlapSec, sampleRate)
        if (rawShift == 0.0) return 0.0

        val positions = knots.inPositionsSec
        if (positions.isEmpty() || positions.size != knots.inFrames.size) return 0.0
        val firstAdvancing = (1 until positions.size).firstOrNull { positions[it] > positions[0] + 1e-9 }
            ?: return 0.0
        val frames = minOf(inn.left.size, inn.right.size)
        if (frames <= 0) return 0.0
        val inEnd = inn.start + frames.toDouble() / sampleRate
        val lo = inn.start + 0.005
        val hi = inEnd - TAIL_MARGIN_SEC
        if (hi <= lo) return 0.0

        // The loopStart marker is shifted as well in canonicalGeometry, so include it in bounds.
        var shiftMin = lo - plan.inn.loopStart
        var shiftMax = hi - plan.inn.loopStart
        for (i in firstAdvancing until positions.size) {
            shiftMin = max(shiftMin, lo - positions[i])
            shiftMax = min(shiftMax, hi - positions[i])
        }
        if (shiftMin > shiftMax) return 0.0
        val shift = rawShift.coerceIn(shiftMin, shiftMax)
        // Clamping must not invert a measured correction or shrink it below the 2 ms deadband.
        if (shift * rawShift <= 0.0 || abs(shift) < MIN_LAG_SEC) return 0.0
        return shift.coerceIn(-MAX_LAG_SEC, MAX_LAG_SEC)
    }

    /** Mono (L+R)/2 sample at an exact source second, with linear interpolation. */
    private fun monoAt(region: LoopRegion, sourceSec: Double, sampleRate: Int): Double? {
        val frame = (sourceSec - region.start) * sampleRate
        val size = minOf(region.left.size, region.right.size)
        if (!frame.isFinite() || frame < 0.0 || frame >= size - 1.0) return null
        val i = frame.toInt()
        val frac = frame - i
        val l = region.left[i] + (region.left[i + 1] - region.left[i]) * frac
        val r = region.right[i] + (region.right[i + 1] - region.right[i]) * frac
        return 0.5 * (l + r)
    }

    /** 2 ms RMS envelope, positive first difference, 250 ms trailing baseline subtraction. */
    private fun onsetEnvelope(signal: DoubleArray): DoubleArray? {
        val hopCount = (signal.size - ENV_WINDOW) / ENV_HOP + 1
        if (hopCount <= BASELINE_HOPS) return null
        val diff = DoubleArray(hopCount)
        var previous = 0.0
        for (h in 0 until hopCount) {
            var sumSq = 0.0
            val from = h * ENV_HOP
            for (j in from until from + ENV_WINDOW) {
                val v = signal[j]
                sumSq += v * v
            }
            val rms = sqrt(sumSq / ENV_WINDOW)
            diff[h] = max(0.0, rms - previous)
            previous = rms
        }
        // Symmetric 3-hop triangular smoothing spreads sparse sub-150 Hz onset impulses over
        // +/-1 hop (6 ms total) with zero phase bias. It lifts normalized kick-train correlation
        // without moving the peak; the 1.5x peak-to-mean gate still rejects flat/noisy signals.
        val smoothed = DoubleArray(hopCount)
        for (h in diff.indices) {
            val left = if (h > 0) diff[h - 1] else diff[h]
            val right = if (h < diff.lastIndex) diff[h + 1] else diff[h]
            smoothed[h] = 0.25 * left + 0.50 * diff[h] + 0.25 * right
        }
        var sum = 0.0
        val onset = DoubleArray(hopCount)
        for (h in smoothed.indices) {
            val baseline = sum / minOf(h, BASELINE_HOPS).coerceAtLeast(1)
            val v = max(0.0, smoothed[h] - baseline)
            onset[h] = v
            sum += smoothed[h]
            if (h >= BASELINE_HOPS) sum -= smoothed[h - BASELINE_HOPS]
        }
        var sumSq = 0.0
        for (v in onset) sumSq += v * v
        val l2 = sqrt(sumSq)
        val rms = sqrt(sumSq / onset.size)
        return if (l2 > MIN_ONSET_L2 && rms > MIN_ONSET_RMS) onset else null
    }

    /** Identical 2nd-order Butterworth low-pass (Q = 1/sqrt(2)), applied forward then backward. */
    private fun lowPassFiltFilt(input: DoubleArray): DoubleArray {
        if (input.isEmpty()) return input
        val w0 = 2.0 * PI * LOWPASS_HZ / ANALYSIS_RATE
        val c = cos(w0)
        val alpha = sin(w0) / (2.0 * sqrt(2.0))
        val a0 = 1.0 + alpha
        val b0 = ((1.0 - c) / 2.0) / a0
        val b1 = (1.0 - c) / a0
        val b2 = b0
        val a1 = (-2.0 * c) / a0
        val a2 = (1.0 - alpha) / a0
        val dcGain = (b0 + b1 + b2) / (1.0 + a1 + a2)

        fun filter(x: DoubleArray): DoubleArray {
            val y = DoubleArray(x.size)
            var x1 = x[0]
            var x2 = x1
            var y1 = dcGain * x1
            var y2 = y1
            for (i in x.indices) {
                val xi = x[i]
                val yi = b0 * xi + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                y[i] = yi
                x2 = x1
                x1 = xi
                y2 = y1
                y1 = yi
            }
            return y
        }

        val forward = filter(input)
        val reversed = DoubleArray(forward.size) { forward[forward.lastIndex - it] }
        val backward = filter(reversed)
        return DoubleArray(backward.size) { backward[backward.lastIndex - it] }
    }
}
