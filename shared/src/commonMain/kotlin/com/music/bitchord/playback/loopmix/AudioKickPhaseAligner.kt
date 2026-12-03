package com.music.bitchord.playback.loopmix

import com.music.bitchord.playback.smart.LoopMix
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Audio-domain micro-alignment of the two decks' actual low-frequency kick onsets.
 *
 * `BeatTracker` grid timestamps carry a few tens of milliseconds of phase jitter relative to the
 * true kick attack. Both decks are mapped to the mix from those grids, so a beat-matched
 * transition can still flam by 20-45 ms even at 0.00% BPM difference. This object measures the
 * residual offset from the decoded PCM itself and returns the source-space shift that the
 * incoming deck must read *later* in order to bring its kick earlier in mix time.
 *
 * The measurement models the acceptance scorecard's beat-phase estimator: the same
 * 4th-order 150 Hz zero-phase lowpass, the same analytic-envelope attack detection and 250 ms
 * local floor, and the same normalized onset cross-correlation over the rendered overlap window
 * (mix seconds 0.05 .. overlap-0.05, the window the deck-solo evidence clips). Two details are
 * load-bearing and were previously wrong:
 *  - the 150 Hz lowpass must run at the full source rate BEFORE any decimation to 6 kHz; sampling
 *    the source at 6 kHz first folds 5.9/6.1/... kHz energy straight into the kick band and turns
 *    the onset envelope into noise (correlation peaks ~0.02, wrong lags);
 *  - residual scoring uses the solo gain windows and the scorecard's ±50 ms search. The initial
 *    search is wider so it can detect a correction beyond the scorecard clamp.
 *
 * Pure commonMain: no platform or JNI dependencies. Analysis is capped at 32 seconds at 6 kHz.
 */
object AudioKickPhaseAligner {
    private const val ANALYSIS_RATE = 6000.0
    private const val LOWPASS_HZ = 105.0
    /** The deck-solo evidence clips mix seconds [0.05, overlap-0.05]; measure the same window. */
    private const val WINDOW_MARGIN_SEC = 0.05
    private const val SOLO_IN_FADE_SEC = 0.020
    private const val SMOOTH_SEC = 0.005
    private const val FLOOR_SEC = 0.25
    private const val HILBERT_RADIUS = 255
    private const val MIN_OVERLAP_SEC = 0.8
    private const val MAX_ANALYSIS_SEC = 32.0
    /** Scorecard parity: the gate searches +/-50 ms (clamped by half a beat, which is always longer). */
    private const val SCORECARD_LAG_SEC = 0.050
    private const val INITIAL_LAG_SEC = 0.095
    private const val MAX_INITIAL_LAG_SEC = 0.115
    private const val WINDOW_SEC = 3.2
    private const val MIN_CONSENSUS_SPLIT_SEC = 3.2
    private const val CONSENSUS_TOL_SEC = 0.008
    /** Correlation lag grid: 1 ms steps at the analysis rate, parabolically refined. */
    private const val LAG_HOP = 6
    private const val HOP_TO_SEC = LAG_HOP / ANALYSIS_RATE
    private const val MIN_LAG_SEC = 0.002
    private const val REFINEMENT_STEPS = 5
    private const val TARGET_RESIDUAL_SEC = 0.003
    private const val MIN_PEAK_CORR = 0.012
    private const val PEAK_TO_MEAN_RATIO = 1.45
    private const val MIN_LOW_BAND_POWER_RATIO = 0.008
    private const val MIN_ONSET_L2 = 1e-6
    private const val MIN_ONSET_RMS = 1e-4
    /** The renderer's incoming fade is 25 ms; never let a shifted handover eat into it. */
    private const val TAIL_MARGIN_SEC = 0.025 + 0.005
    /** ScriptExecutionGuard's executable per-knot-interval stretch-rate bounds. */
    private const val MIN_KNOT_RATE = 0.75
    private const val MAX_KNOT_RATE = 1.35

    /** Windowed Hilbert taps (type-III FIR, Hamming-windowed), centered on the sample. */
    private val hilbertTaps = DoubleArray((HILBERT_RADIUS + 1) / 2) { index ->
        val offset = 2 * index + 1
        2.0 / (PI * offset) * (0.54 + 0.46 * cos(PI * offset / HILBERT_RADIUS))
    }

    /** Two cascaded RBJ biquads = a 4th-order Butterworth lowpass at [LOWPASS_HZ]. */
    private class Biquad(b0: Double, b1: Double, b2: Double, a1: Double, a2: Double) {
        private val b0 = b0; private val b1 = b1; private val b2 = b2
        private val a1 = a1; private val a2 = a2
        private val dcGain = (b0 + b1 + b2) / (1.0 + a1 + a2)

        fun filtfilt(x: DoubleArray): DoubleArray {
            val forward = forward(x)
            val reversed = DoubleArray(forward.size) { forward[forward.lastIndex - it] }
            val backward = forward(reversed)
            return DoubleArray(backward.size) { backward[backward.lastIndex - it] }
        }

        private fun forward(x: DoubleArray): DoubleArray {
            val y = DoubleArray(x.size)
            var x1 = x[0]
            var x2 = x1
            var y1 = dcGain * x1
            var y2 = y1
            for (i in x.indices) {
                val xi = x[i]
                val yi = b0 * xi + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                y[i] = yi
                x2 = x1; x1 = xi; y2 = y1; y1 = yi
            }
            return y
        }
    }

    private fun lowpassBiquads(sampleRate: Double): List<Biquad> {
        val w0 = 2.0 * PI * LOWPASS_HZ / sampleRate
        val c = cos(w0)
        val s = sin(w0)
        return listOf(0.54120, 1.30656).map { q ->
            val alpha = s / (2.0 * q)
            val a0 = 1.0 + alpha
            Biquad(((1.0 - c) / 2.0) / a0, (1.0 - c) / a0, ((1.0 - c) / 2.0) / a0, (-2.0 * c) / a0, (1.0 - alpha) / a0)
        }
    }

    /**
     * Positive result means the incoming deck's audible kick is LATE by this many MIX seconds, so
     * the incoming knot map must read later in its source buffer to bring the kick earlier.
     * Sign convention (shared with the acceptance scorecard):
     *   corr(lag) = sum_t onsetOut[t] * onsetIn[t + lag].
     * If the incoming kick is 26 ms late in the mix, onsetIn[t + 26 ms] matches onsetOut[t], so the
     * peak is at +26 ms.
     *
     * The correlation runs on both decks along the *mix* timeline, so the returned lag is in mix
     * seconds, not source seconds. Callers that shift source-space knots must convert by the
     * incoming deck's source-per-mix rate (see [alignIncomingKnots]).
     */
    fun measureOffsetSec(
        out: LoopRegion,
        inn: LoopRegion,
        knots: DeckKnots,
        overlapSec: Double,
        sampleRate: Int,
        outLoop: LoopMix.Pick? = null,
        incomingStartMixSec: Double = Double.NEGATIVE_INFINITY,
        outStopAtSec: Double = Double.POSITIVE_INFINITY,
    ): Double {
        val lagSec = usableLagSec(out, inn, knots, overlapSec, sampleRate, outLoop,
            incomingStartMixSec, outStopAtSec, SCORECARD_LAG_SEC, requireConfidence = true) ?: return 0.0
        return if (abs(lagSec) >= MIN_LAG_SEC) lagSec else 0.0
    }

    /**
     * The correlation peak in mix seconds, or null when the overlap carries no usable evidence
     * (degenerate input, a weak peak, or reliable halves demanding incompatible corrections).
     * A small but *measured* lag is returned as-is, so a caller can tell
     * "already aligned" from "nothing measurable".
     */
    private fun usableLagSec(
        out: LoopRegion,
        inn: LoopRegion,
        knots: DeckKnots,
        overlapSec: Double,
        sampleRate: Int,
        outLoop: LoopMix.Pick?,
        incomingStartMixSec: Double,
        outStopAtSec: Double,
        maxLagSec: Double,
        requireConfidence: Boolean,
    ): Double? {
        if (sampleRate <= 0 || !overlapSec.isFinite() || overlapSec < MIN_OVERLAP_SEC) return null
        if (knots.outFrames.size < 2 || knots.inFrames.size < 2 ||
            knots.outFrames.size != knots.outPositionsSec.size ||
            knots.inFrames.size != knots.inPositionsSec.size
        ) return null
        if (out.left.isEmpty() || out.right.isEmpty() || inn.left.isEmpty() || inn.right.isEmpty()) return null
        if (out.left.size != out.right.size || inn.left.size != inn.right.size) return null

        val windowStart = WINDOW_MARGIN_SEC
        val windowEnd = minOf(overlapSec, MAX_ANALYSIS_SEC) - WINDOW_MARGIN_SEC
        if (windowEnd - windowStart < MIN_OVERLAP_SEC) return null
        val sr = sampleRate.toDouble()
        val count = ((windowEnd - windowStart) * sr).toInt()

        val outSignal = DoubleArray(count)
        val inSignal = DoubleArray(count)
        val inAudibleAt = incomingStartMixSec + SOLO_IN_FADE_SEC
        for (j in 0 until count) {
            val mixSec = windowStart + j / sr
            if (mixSec < outStopAtSec) {
                val source = PlaybackGeometryQualification.knotSourceAt(
                    knots.outFrames, knots.outPositionsSec, mixSec, sampleRate,
                )
                if (source != null) {
                    val wrapped = if (outLoop != null && source >= outLoop.loopEnd && outLoop.loopEnd > outLoop.loopStart) {
                        outLoop.loopStart + (source - outLoop.loopStart) % (outLoop.loopEnd - outLoop.loopStart)
                    } else source
                    outSignal[j] = monoAt(out, wrapped, sampleRate) ?: 0.0
                }
            }
            if (mixSec >= inAudibleAt) {
                val source = PlaybackGeometryQualification.knotSourceAt(
                    knots.inFrames, knots.inPositionsSec, mixSec, sampleRate,
                )
                if (source != null) inSignal[j] = monoAt(inn, source, sampleRate) ?: 0.0
            }
        }

        // Identical zero-phase 150 Hz lowpass on both decks at the FULL source rate, before any
        // decimation: this is the anti-aliasing step. Decimating the raw source first folds
        // 5.9/6.1/... kHz energy into the kick band and destroys the measurement.
        val outOnset = onsetEnvelope(outSignal, sr, requireConfidence) ?: return null
        val inOnset = onsetEnvelope(inSignal, sr, requireConfidence) ?: return null

        val activeStartHop = if (incomingStartMixSec.isFinite() && inAudibleAt > windowStart) {
            ((inAudibleAt - windowStart) * ANALYSIS_RATE).roundToInt().coerceIn(0, outOnset.size)
        } else {
            0
        }
        val activeEndHop = if (outStopAtSec.isFinite() && outStopAtSec < windowEnd) {
            ((outStopAtSec - windowStart) * ANALYSIS_RATE).roundToInt().coerceIn(activeStartHop, outOnset.size)
        } else {
            outOnset.size
        }
        val activeSpan = activeEndHop - activeStartHop
        val rangeStart = if (activeSpan >= ANALYSIS_RATE) activeStartHop else 0
        val rangeEnd = if (activeSpan >= ANALYSIS_RATE) activeEndHop else outOnset.size
        val span = rangeEnd - rangeStart
        if (span < ANALYSIS_RATE) return null

        val numWindows = if (span >= (MIN_CONSENSUS_SPLIT_SEC * ANALYSIS_RATE).roundToInt()) {
            max(2, (span / (WINDOW_SEC * ANALYSIS_RATE)).roundToInt())
        } else {
            1
        }
        val candidates = ArrayList<WindowVote>(numWindows)
        for (w in 0 until numWindows) {
            val wStart = rangeStart + (span.toLong() * w / numWindows).toInt()
            val wEnd = rangeStart + (span.toLong() * (w + 1) / numWindows).toInt()
            val wNorms = correlations(outOnset, inOnset, wStart, wEnd, maxLagSec)
            val wPeak = wNorms.indices.maxBy { wNorms[it] }
            if (wNorms[wPeak] <= 0.0) continue
            val isInterior = wPeak in 1 until wNorms.lastIndex
            val distinct = if (requireConfidence) {
                isInterior && hasDistinctPeak(wNorms, wPeak)
            } else {
                isInterior || wNorms[wPeak] >= MIN_PEAK_CORR
            }
            if (distinct) {
                candidates += WindowVote(
                    norms = wNorms,
                    peakIdx = wPeak,
                    peakVal = wNorms[wPeak],
                    lagSec = refinedLagSec(wNorms, wPeak),
                )
            }
        }
        if (candidates.isEmpty()) return null

        var bestCluster: List<WindowVote> = emptyList()
        var bestScore = Double.NEGATIVE_INFINITY
        var bestCenterLag = 0.0
        var bestPeakSum = 0.0
        for (anchor in candidates) {
            val members = candidates.filter { abs(it.lagSec - anchor.lagSec) <= CONSENSUS_TOL_SEC }
            val sumPeak = members.sumOf { it.peakVal }
            // Consensus size and total normalized correlation jointly rank clusters, with a tiny
            // tie-breaker toward smaller abs lag for half/full-beat phase-fold disambiguation.
            val score = members.size * 0.25 + sumPeak - 0.01 * abs(anchor.lagSec)
            if (score > bestScore) {
                bestScore = score
                bestCluster = members
                bestCenterLag = members.sumOf { it.lagSec } / members.size
                bestPeakSum = sumPeak
            }
        }
        if (bestCluster.isEmpty()) return null

        if (requireConfidence && candidates.size >= 2) {
            val competitors = candidates.filter { abs(it.lagSec - bestCenterLag) > SCORECARD_LAG_SEC }
            if (competitors.isNotEmpty()) {
                var maxCompSize = 0
                var maxCompPeakSum = 0.0
                for (c in competitors) {
                    val compMembers = competitors.filter { abs(it.lagSec - c.lagSec) <= CONSENSUS_TOL_SEC }
                    val cSize = compMembers.size
                    val cPeakSum = compMembers.sumOf { it.peakVal }
                    if (cSize > maxCompSize || (cSize == maxCompSize && cPeakSum > maxCompPeakSum)) {
                        maxCompSize = cSize
                        maxCompPeakSum = cPeakSum
                    }
                }
                if (maxCompSize >= bestCluster.size && maxCompPeakSum >= 0.85 * bestPeakSum) return null
            }
        }

        val consensusNorms = DoubleArray(bestCluster.first().norms.size)
        for (m in bestCluster) {
            for (i in consensusNorms.indices) consensusNorms[i] += m.norms[i]
        }
        for (i in consensusNorms.indices) consensusNorms[i] /= bestCluster.size.toDouble()
        val peakIdx = consensusNorms.indices.maxBy { consensusNorms[it] }
        if (consensusNorms[peakIdx] <= 0.0) return null
        if (requireConfidence && !hasDistinctPeak(consensusNorms, peakIdx)) return null
        return refinedLagSec(consensusNorms, peakIdx)
    }

    private data class WindowVote(
        val norms: DoubleArray,
        val peakIdx: Int,
        val peakVal: Double,
        val lagSec: Double,
    )

    private fun refinedLagSec(norms: DoubleArray, peakIdx: Int): Double {
        val bestLag = (peakIdx - norms.size / 2) * HOP_TO_SEC
        if (peakIdx <= 0 || peakIdx >= norms.lastIndex) return bestLag
        val left = norms[peakIdx - 1]
        val right = norms[peakIdx + 1]
        val denom = left - 2.0 * norms[peakIdx] + right
        return if (denom < -1e-12) {
            bestLag + HOP_TO_SEC * (0.5 * (left - right) / denom).coerceIn(-1.0, 1.0)
        } else bestLag
    }

    private fun hasDistinctPeak(norms: DoubleArray, peakIdx: Int): Boolean {
        val bestNorm = norms[peakIdx]
        if (bestNorm < MIN_PEAK_CORR) return false
        var positiveSum = 0.0
        var positiveCount = 0
        for (v in norms) {
            if (v > 0.0) {
                positiveSum += v
                positiveCount++
            }
        }
        val meanPositive = if (positiveCount > 0) positiveSum / positiveCount else 0.0
        return meanPositive > 0.0 && bestNorm >= PEAK_TO_MEAN_RATIO * meanPositive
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
        outStopAtSec: Double = clock.releaseAt,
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
        val outLoop = plan.out.takeIf { plan.outLoops }
        val initialMaxLagSec = min(MAX_INITIAL_LAG_SEC, max(INITIAL_LAG_SEC, outBeat * 0.35))
        fun lagFor(candidate: DeckKnots, initial: Boolean): Double? {
            val handoverTrack = candidate.inPositionsSec.lastOrNull() ?: return null
            val incomingStartMixSec = PlaybackIncomingStart.incomingStartFor(clock, handoverTrack).first
            return usableLagSec(out, inn, candidate, overlapSec, sampleRate, outLoop, incomingStartMixSec,
                outStopAtSec, if (initial) initialMaxLagSec else SCORECARD_LAG_SEC, requireConfidence = initial)
        }
        val measuredMixLagSec = lagFor(knots, initial = true) ?: return 0.0
        if (abs(measuredMixLagSec) < MIN_LAG_SEC) return 0.0
        // The correlation lag is in MIX seconds, but the knots are source coordinates. On a
        // folded (half/double-time) pair the incoming source advances at 0.5x or 2x the mix rate,
        // so applying the mix lag directly as a source shift over/under-corrects by exactly that
        // factor (the anchor3/anchor5/g10 residual beat-phase lag). Convert before clamping.
        val sourceRate = incomingSourceRatePerMixSec(knots)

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
        // Shifting only from the first advancing knot bends that one knot interval's rate; keep it
        // inside ScriptExecutionGuard's executable bounds so the emitted script cannot be refused.
        // (Synthetic folded maps whose own rate is already outside those bounds are left alone.)
        val bendSpan = (knots.inFrames[firstAdvancing] - knots.inFrames[firstAdvancing - 1]) / knots.sampleRate.toDouble()
        if (bendSpan > 0.0) {
            val bendBase = positions[firstAdvancing] - positions[firstAdvancing - 1]
            val bendRate = bendBase / bendSpan
            if (bendRate in MIN_KNOT_RATE..MAX_KNOT_RATE) {
                shiftMin = max(shiftMin, MIN_KNOT_RATE * bendSpan - bendBase + 1e-9)
                shiftMax = min(shiftMax, MAX_KNOT_RATE * bendSpan - bendBase - 1e-9)
            }
        }
        val shiftCap = initialMaxLagSec * sourceRate
        shiftMin = max(shiftMin, -shiftCap)
        shiftMax = min(shiftMax, shiftCap)
        if (shiftMin > shiftMax) return 0.0

        var bestShift = Double.NaN
        var bestResidual = Double.MAX_VALUE
        var candidate = (measuredMixLagSec * sourceRate).coerceIn(shiftMin, shiftMax)
        val tried = mutableSetOf<Double>()
        for (step in 0..REFINEMENT_STEPS) {
            if (!tried.add(candidate)) break
            val residual = lagFor(shiftIncomingPositions(knots, firstAdvancing, candidate), initial = false) ?: break
            val magnitude = abs(residual)
            val improves = when {
                magnitude <= TARGET_RESIDUAL_SEC && bestResidual <= TARGET_RESIDUAL_SEC -> abs(candidate) < abs(bestShift)
                else -> magnitude < bestResidual || (magnitude == bestResidual && abs(candidate) < abs(bestShift))
            }
            if (improves) {
                bestResidual = magnitude
                bestShift = candidate
            }
            candidate = (candidate + residual * sourceRate).coerceIn(shiftMin, shiftMax)
        }
        // The 2 ms deadband is a mix-time quantity: compare the applied source shift divided back
        // by the source rate.
        if (!bestShift.isFinite() || abs(bestShift / sourceRate) < MIN_LAG_SEC) return 0.0
        return bestShift
    }

    /** The same knot map with every advancing incoming knot read [shift] seconds later. */
    private fun shiftIncomingPositions(knots: DeckKnots, firstAdvancing: Int, shift: Double): DeckKnots {
        if (shift == 0.0) return knots
        val positions = knots.inPositionsSec.copyOf()
        for (i in firstAdvancing until positions.size) positions[i] += shift
        return DeckKnots(
            knots.outFrames, knots.outPositionsSec, knots.inFrames, positions,
            knots.outGridSource, knots.inGridSource, knots.sampleRate,
        )
    }

    /**
     * Median source-seconds-per-mix-second rate of the incoming knot map (1.0 when unmeasurable).
     * A folded pair returns ~0.5 or ~2.0; a stretched pair returns its beat-match ratio.
     */
    private fun incomingSourceRatePerMixSec(knots: DeckKnots): Double {
        val frames = knots.inFrames
        val positions = knots.inPositionsSec
        if (frames.size < 2 || positions.size != frames.size || knots.sampleRate <= 0) return 1.0
        val rates = ArrayList<Double>(frames.size - 1)
        for (i in 1 until frames.size) {
            val mixSec = (frames[i] - frames[i - 1]) / knots.sampleRate
            val sourceSec = positions[i] - positions[i - 1]
            if (mixSec > 1e-6) {
                val rate = sourceSec / mixSec
                if (rate.isFinite() && rate > 0.05) rates += rate
            }
        }
        if (rates.isEmpty()) return 1.0
        rates.sort()
        return rates[rates.size / 2]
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

    /**
     * The scorecard's <150 Hz percussive onset envelope, evaluated at [ANALYSIS_RATE]:
     * 150 Hz zero-phase Butterworth-4 lowpass at the source rate, alias-free box decimation to
     * 6 kHz, windowed-Hilbert analytic amplitude smoothed over 5 ms, positive first difference
     * (the attack), minus a 250 ms centered local floor.
     */
    private fun onsetEnvelope(signal: DoubleArray, sourceRate: Double, requireConfidence: Boolean): DoubleArray? {
        if (signal.isEmpty()) return null
        var low = signal
        for (biquad in lowpassBiquads(sourceRate)) low = biquad.filtfilt(low)
        if (requireConfidence && centeredPower(low) < MIN_LOW_BAND_POWER_RATIO * centeredPower(signal)) return null

        val decimation = (sourceRate / ANALYSIS_RATE).roundToInt().coerceAtLeast(1)
        val decimated = DoubleArray(low.size / decimation) { index ->
            var sum = 0.0
            val base = index * decimation
            for (k in 0 until decimation) sum += low[base + k]
            sum / decimation
        }
        if (decimated.isEmpty()) return null

        val envelope = DoubleArray(decimated.size) { n ->
            var quadrature = 0.0
            for (tap in hilbertTaps.indices) {
                val offset = 2 * tap + 1
                val before = decimated[(n - offset).coerceAtLeast(0)]
                val after = decimated[(n + offset).coerceAtMost(decimated.lastIndex)]
                quadrature += hilbertTaps[tap] * (before - after)
            }
            sqrt(decimated[n] * decimated[n] + quadrature * quadrature)
        }

        val smoothed = centeredBoxMean(envelope, (SMOOTH_SEC * ANALYSIS_RATE).roundToInt().coerceAtLeast(1))
        val attack = DoubleArray(smoothed.size)
        for (n in 1 until smoothed.size) attack[n] = max(0.0, smoothed[n] - smoothed[n - 1])
        val floor = centeredBoxMean(attack, (FLOOR_SEC * ANALYSIS_RATE).roundToInt().coerceAtLeast(1))
        val onset = DoubleArray(attack.size) { n -> max(0.0, attack[n] - floor[n]) }

        var sumSq = 0.0
        for (v in onset) sumSq += v * v
        val l2 = sqrt(sumSq)
        val rms = sqrt(sumSq / onset.size)
        return if (l2 > MIN_ONSET_L2 && rms > MIN_ONSET_RMS) onset else null
    }

    private fun centeredPower(samples: DoubleArray): Double {
        val mean = samples.average()
        var power = 0.0
        for (sample in samples) {
            val centered = sample - mean
            power += centered * centered
        }
        return power / samples.size
    }

    /** Centered moving average with edge clamping, via prefix sums. */
    private fun centeredBoxMean(x: DoubleArray, window: Int): DoubleArray {
        val prefix = DoubleArray(x.size + 1)
        for (i in x.indices) prefix[i + 1] = prefix[i] + x[i]
        val half = window / 2
        return DoubleArray(x.size) { i ->
            val lo = (i - half).coerceAtLeast(0)
            val hi = (i + half + 1).coerceAtMost(x.size)
            (prefix[hi] - prefix[lo]) / (hi - lo)
        }
    }

    /**
     * Normalized onset cross-correlation over ±[maxLagSec] in [LAG_HOP]
     * analysis-rate steps, restricted to [start, end): corr(lag) ~ sum onsetOut[t]*onsetIn[t+lag].
     */
    private fun correlations(
        onsetOut: DoubleArray, onsetIn: DoubleArray, start: Int, end: Int, maxLagSec: Double,
    ): DoubleArray {
        val maxLag = (maxLagSec * ANALYSIS_RATE).roundToInt()
        val lagCount = 2 * (maxLag / LAG_HOP) + 1
        val norms = DoubleArray(lagCount)
        val from = start.coerceIn(0, minOf(onsetOut.size, onsetIn.size))
        val to = end.coerceIn(from, minOf(onsetOut.size, onsetIn.size))
        for (index in norms.indices) {
            val lag = (index - lagCount / 2) * LAG_HOP
            val lo = maxOf(from, from - lag)
            val hi = minOf(to, to - lag)
            if (hi - lo < ANALYSIS_RATE) continue
            var sumOut = 0.0
            var sumIn = 0.0
            var sumProduct = 0.0
            var powerOut = 0.0
            var powerIn = 0.0
            for (hop in lo until hi) {
                val outgoing = onsetOut[hop]
                val incoming = onsetIn[hop + lag]
                sumOut += outgoing
                sumIn += incoming
                sumProduct += outgoing * incoming
                powerOut += outgoing * outgoing
                powerIn += incoming * incoming
            }
            val points = hi - lo
            val varianceOut = powerOut - sumOut * sumOut / points
            val varianceIn = powerIn - sumIn * sumIn / points
            if (varianceOut > 0.0 && varianceIn > 0.0) {
                norms[index] = (sumProduct - sumOut * sumIn / points) / sqrt(varianceOut * varianceIn)
            }
        }
        return norms
    }
}
