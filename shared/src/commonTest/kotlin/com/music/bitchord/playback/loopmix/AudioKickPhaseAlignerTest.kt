package com.music.bitchord.playback.loopmix

import com.music.bitchord.playback.smart.LoopMix
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Audio-domain kick-phase measurement against synthetic <100 Hz kick trains.
 *
 * A positive source-space delay means deck B's kick is late in source time, so B must read later
 * in its buffer to bring the kick earlier in mix time. These tests pin both the sign convention
 * and the residual after the correction is applied to the incoming knot map.
 */
class AudioKickPhaseAlignerTest {
    private val sampleRate = 48_000

    /** Mono-duplicated, exponentially decaying 55 Hz kick at every beat plus [delaySec]. */
    private fun kickTrain(
        beatSec: Double,
        delaySec: Double,
        regionStart: Double,
        seconds: Double,
    ): LoopRegion {
        val frames = (seconds * sampleRate).toInt()
        val left = FloatArray(frames)
        val right = FloatArray(frames)
        var beat = 0
        while (true) {
            val center = beat * beatSec + delaySec
            if (center < regionStart) {
                beat++
                continue
            }
            if (center >= regionStart + seconds) break
            val startFrame = ((center - regionStart) * sampleRate).toInt()
            val length = (0.18 * sampleRate).toInt()
            for (i in 0 until length) {
                val idx = startFrame + i
                if (idx >= frames) break
                val t = i.toDouble() / sampleRate
                val value = (0.85 * exp(-35.0 * t) * sin(2.0 * PI * 55.0 * t)).toFloat()
                left[idx] += value
                right[idx] += value
            }
            beat++
        }
        return LoopRegion(left, right, regionStart)
    }

    /** One knot per beat, as `PlaybackChoreoPreparation.knotsFor` produces. */
    private fun beatKnots(
        beatSec: Double,
        seconds: Double,
        outShiftSec: Double = 0.0,
        inShiftSec: Double = 0.0,
        anchorFirstIn: Boolean = false,
    ): DeckKnots {
        val frames = ArrayList<Double>()
        val outPositions = ArrayList<Double>()
        val inPositions = ArrayList<Double>()
        var beat = 0
        while (beat * beatSec <= seconds + 1e-9) {
            val t = beat * beatSec
            frames.add(t * sampleRate)
            outPositions.add(t + outShiftSec)
            inPositions.add(t + if (anchorFirstIn && beat == 0) 0.0 else inShiftSec)
            beat++
        }
        val f = frames.toDoubleArray()
        return DeckKnots(
            f, outPositions.toDoubleArray(), f.copyOf(), inPositions.toDoubleArray(),
            GridSource.CLOCK, GridSource.CLOCK, sampleRate,
        )
    }

    /** Measure from beat 1 onward: the anchored first segment is a deliberate rate tilt. */
    private fun fromBeatOne(knots: DeckKnots): DeckKnots = DeckKnots(
        knots.outFrames.copyOfRange(1, knots.outFrames.size),
        knots.outPositionsSec.copyOfRange(1, knots.outPositionsSec.size),
        knots.inFrames.copyOfRange(1, knots.inFrames.size),
        knots.inPositionsSec.copyOfRange(1, knots.inPositionsSec.size),
        knots.outGridSource, knots.inGridSource, knots.sampleRate,
    )

    private fun straightPlan(): Pair<LoopMix.Plan, LoopMix.Clock> {
        val pick = LoopMix.Pick(0.0, 0.0, 0, 0.5, 120.0, 0.0, LoopMix.Check.MASK)
        val plan = LoopMix.Plan(
            out = pick, inn = pick, fold = 1.0,
            enterBars = 1, rampBars = 2, exitBars = 1, totalBars = 4,
            outLoops = false, inLoops = false, nativeIncoming = false,
        )
        return plan to LoopMix.Clock(plan)
    }

    @Test
    fun measuresRepeatingOutgoingPcmBeyondThePreparedSourceRegion() {
        val outgoing = kickTrain(0.5, 0.0, 0.0, 2.1)
        val incoming = kickTrain(0.5, 0.025, 0.0, 8.5)
        val knots = beatKnots(0.5, 8.0)
        val later = DeckKnots(
            knots.outFrames, knots.outPositionsSec.map { it + 4.0 }.toDoubleArray(),
            knots.inFrames, knots.inPositionsSec, knots.outGridSource, knots.inGridSource, sampleRate,
        )
        val loop = LoopMix.Pick(0.0, 2.0, 1, 0.5, 120.0, 0.0, LoopMix.Check.MASK)
        val measured = AudioKickPhaseAligner.measureOffsetSec(outgoing, incoming, later, 8.0, sampleRate, loop)
        assertEquals(0.025, measured, 0.003)
    }

    @Test
    fun rejectsOppositePhaseDriftInTheTwoHalves() {
        val output = kickTrain(0.5, 0.0, 0.0, 8.5)
        val late = kickTrain(0.5, 0.028, 0.0, 8.5)
        val early = kickTrain(0.5, -0.026, 0.0, 8.5)
        val incoming = LoopRegion(
            late.left.copyOf().also { early.left.copyInto(it, 4 * sampleRate, 4 * sampleRate) },
            late.right.copyOf().also { early.right.copyInto(it, 4 * sampleRate, 4 * sampleRate) },
            0.0,
        )
        assertEquals(0.0, AudioKickPhaseAligner.measureOffsetSec(output, incoming, beatKnots(0.5, 8.0), 8.0, sampleRate))
    }

    @Test
    fun aSingleLoudWindowCannotOverrideThreeMatchingWindows() {
        val outgoing = kickTrain(0.5, 0.0, 0.0, 8.5)
        val consistent = kickTrain(0.5, -0.026, 0.0, 8.5)
        val outlier = kickTrain(0.5, 0.043, 0.0, 8.5)
        val samples = consistent.left.copyOf()
        for (frame in 2 * sampleRate until 4 * sampleRate) samples[frame] = 8f * outlier.left[frame]
        val incoming = LoopRegion(samples, samples, 0.0)
        assertEquals(-0.026, AudioKickPhaseAligner.measureOffsetSec(
            outgoing, incoming, beatKnots(0.5, 8.0), 8.0, sampleRate,
        ), 0.003)
    }

    @Test
    fun detectsIncomingKickLateBy28MsAt120Bpm() {
        val beatSec = 0.5
        val delay = 0.028
        val out = kickTrain(beatSec, 0.0, 0.0, 8.5)
        val inn = kickTrain(beatSec, delay, 0.0, 8.5)
        val knots = beatKnots(beatSec, 8.2)
        val measured = AudioKickPhaseAligner.measureOffsetSec(out, inn, knots, 8.0, sampleRate)
        assertEquals(delay, measured, 0.003, "late deck must report a positive source shift")

        // Mirror CanonicalGeometryBuilder: knot 0 stays on the frozen entry anchor while every
        // later beat reads +measured later in B's source.
        val aligned = beatKnots(beatSec, 8.2, inShiftSec = measured, anchorFirstIn = true)
        assertEquals(0.0, aligned.inPositionsSec[0], 1e-12, "frozen entry knot must stay anchored")
        for (beat in 1 until aligned.inPositionsSec.size) {
            assertEquals(measured, aligned.inPositionsSec[beat] - beat * beatSec, 1e-12)
        }
        val residual = AudioKickPhaseAligner.measureOffsetSec(out, inn, fromBeatOne(aligned), 8.0, sampleRate)
        assertTrue(abs(residual) < 0.002, "residual lag after correction was ${residual * 1000.0} ms")
    }

    @Test
    fun detectsIncomingKickEarlyBy32MsAt128Bpm() {
        val beatSec = 60.0 / 128.0
        val delay = -0.032
        val out = kickTrain(beatSec, 0.0, 0.0, 8.5)
        val inn = kickTrain(beatSec, delay, 0.0, 8.5)
        val knots = beatKnots(beatSec, 8.2)
        val measured = AudioKickPhaseAligner.measureOffsetSec(out, inn, knots, 8.0, sampleRate)
        assertEquals(delay, measured, 0.003, "early deck must report a negative source shift")

        val aligned = beatKnots(beatSec, 8.2, inShiftSec = measured, anchorFirstIn = true)
        assertEquals(0.0, aligned.inPositionsSec[0], 1e-12, "frozen entry knot must stay anchored")
        for (beat in 1 until aligned.inPositionsSec.size) {
            assertEquals(measured, aligned.inPositionsSec[beat] - beat * beatSec, 1e-12)
        }
        val residual = AudioKickPhaseAligner.measureOffsetSec(out, inn, fromBeatOne(aligned), 8.0, sampleRate)
        assertTrue(abs(residual) < 0.002, "residual lag after correction was ${residual * 1000.0} ms")
    }

    @Test
    fun measuresKickLagDespiteFoldingHighFrequencyContentIntoTheKickBand() {
        // Regression (vc104 G11): the analysis used to point-sample the 48 kHz source at 6 kHz,
        // folding 5.9/6.1 kHz energy straight into the <150 Hz kick band and turning the onset
        // envelope into noise. A loud 5.93 kHz tone (aliased to 102 Hz under point sampling) must
        // not disturb the measured 25 ms kick lag.
        val beatSec = 0.5
        val delay = 0.025
        val out = kickTrain(beatSec, 0.0, 0.0, 8.5)
        val inn = kickTrain(beatSec, delay, 0.0, 8.5)
        val frames = inn.left.size
        val tone = FloatArray(frames) { i ->
            (0.6 * sin(2.0 * PI * 5930.0 * i / sampleRate)).toFloat()
        }
        val noisy = LoopRegion(
            FloatArray(frames) { inn.left[it] + tone[it] },
            FloatArray(frames) { inn.right[it] + tone[it] },
            0.0,
        )
        val knots = beatKnots(beatSec, 8.2)
        val measured = AudioKickPhaseAligner.measureOffsetSec(out, noisy, knots, 8.0, sampleRate)
        assertEquals(delay, measured, 0.003, "anti-aliased analysis must reject folded treble")
    }

    @Test
    fun measuresAKickLagAtTheSearchBoundaryEdge() {
        // Regression (vc104 G11): the search used to stop at +/-44 ms, so 45-48 ms beat-tracker
        // phase offsets were clamped or rejected. The scorecard-equivalent +/-50 ms window must
        // measure a 45 ms late incoming kick.
        val beatSec = 0.5
        val delay = 0.045
        val out = kickTrain(beatSec, 0.0, 0.0, 8.5)
        val inn = kickTrain(beatSec, delay, 0.0, 8.5)
        val measured = AudioKickPhaseAligner.measureOffsetSec(out, inn, beatKnots(beatSec, 8.2), 8.0, sampleRate)
        assertEquals(delay, measured, 0.003, "a 45 ms lag is inside the scorecard's +/-50 ms search")
    }

    @Test
    fun correctsInitialLagBeyondTheScorecardClamp() {
        val (plan, clock) = straightPlan()
        val out = kickTrain(0.5, 0.0, 0.0, 8.5)
        val inn = kickTrain(0.5, 0.055, 0.0, 8.5)
        val knots = beatKnots(0.5, 8.0)

        val shift = AudioKickPhaseAligner.alignIncomingKnots(plan, clock, knots, out, inn, sampleRate)

        assertEquals(0.055, shift, 0.003)
        val aligned = beatKnots(0.5, 8.0, inShiftSec = shift, anchorFirstIn = true)
        assertTrue(abs(AudioKickPhaseAligner.measureOffsetSec(out, inn, aligned, 8.0, sampleRate)) <= 0.003)
    }

    @Test
    fun recoversMinus85MsOutlierOffsetWithTightResidualWithinTenMs() {
        val (basePlan, _) = straightPlan()
        val pick = LoopMix.Pick(1.0, 1.0, 0, 0.5, 120.0, 0.0, LoopMix.Check.MASK)
        val plan = basePlan.copy(inn = pick)
        val clock = LoopMix.Clock(plan)
        val out = kickTrain(0.5, 0.0, 0.0, 8.5)
        val inn = kickTrain(0.5, -0.085, 0.0, 9.5)
        val rawKnots = beatKnots(0.5, 8.0)
        val knots = DeckKnots(
            rawKnots.outFrames,
            rawKnots.outPositionsSec,
            rawKnots.inFrames,
            rawKnots.inPositionsSec.map { it + 1.0 }.toDoubleArray(),
            rawKnots.outGridSource,
            rawKnots.inGridSource,
            sampleRate,
        )

        val shift = AudioKickPhaseAligner.alignIncomingKnots(plan, clock, knots, out, inn, sampleRate)
        assertEquals(-0.085, shift, 0.005)
        val aligned = DeckKnots(
            knots.outFrames,
            knots.outPositionsSec,
            knots.inFrames,
            knots.inPositionsSec.mapIndexed { idx, p -> if (idx == 0) p else p + shift }.toDoubleArray(),
            knots.outGridSource,
            knots.inGridSource,
            sampleRate,
        )
        val residual = AudioKickPhaseAligner.measureOffsetSec(out, inn, fromBeatOne(aligned), 8.0, sampleRate)
        assertTrue(abs(residual) <= 0.010, "residual lag was ${residual * 1000.0} ms")
    }

    @Test
    fun ignoresIncomingBeforeEntryAndOutgoingAfterStop() {
        fun louderOutside(region: LoopRegion, from: Int, to: Int): LoopRegion {
            val samples = region.left.copyOf()
            for (frame in from until to) samples[frame] *= 8f
            return LoopRegion(samples, samples, region.start)
        }
        val out = kickTrain(0.5, 0.0, 0.0, 8.5)
        val inn = kickTrain(0.5, 0.028, 0.0, 8.5)
        val knots = beatKnots(0.5, 8.0)
        fun measure(outgoing: LoopRegion, incoming: LoopRegion) = AudioKickPhaseAligner.measureOffsetSec(
            outgoing, incoming, knots, 8.0, sampleRate,
            incomingStartMixSec = 1.52, outStopAtSec = 6.75,
        )

        val measured = measure(out, inn)
        assertEquals(0.028, measured, 0.003)
        assertEquals(measured, measure(louderOutside(out, (6.75 * sampleRate).toInt(), out.left.size),
            louderOutside(inn, 0, (1.54 * sampleRate).toInt())), 1e-9)
    }

    @Test
    fun clampedHalfPeakDoesNotVetoTheWholeWindow() {
        val out = kickTrain(0.5, 0.0, 0.0, 8.5)
        val beyondSearch = kickTrain(0.5, 0.074, 0.0, 8.5)
        val early = kickTrain(0.5, -0.020, 0.0, 8.5)
        val samples = early.left.copyOf()
        for (frame in 0 until 4 * sampleRate) samples[frame] = 0.6f * beyondSearch.left[frame]
        val incoming = LoopRegion(samples, samples, 0.0)

        val measured = AudioKickPhaseAligner.measureOffsetSec(out, incoming, beatKnots(0.5, 8.0), 8.0, sampleRate)

        assertEquals(-0.020, measured, 0.003)
    }

    @Test
    fun silentAndUncorrelatedIncomingAudioAreNotShifted() {
        val beatSec = 0.5
        val out = kickTrain(beatSec, 0.0, 0.0, 8.5)
        val knots = beatKnots(beatSec, 8.2)

        val silent = LoopRegion(FloatArray((8.5 * sampleRate).toInt()), FloatArray((8.5 * sampleRate).toInt()), 0.0)
        assertEquals(0.0, AudioKickPhaseAligner.measureOffsetSec(out, silent, knots, 8.0, sampleRate))

        var seed = 1234L
        fun next(): Double {
            seed = (seed * 6364136223846793005L + 1442695040888963407L)
            return (((seed ushr 33).toDouble() / (1L shl 31).toDouble()) - 1.0) * 0.3
        }
        val noise = FloatArray((8.5 * sampleRate).toInt()) { next().toFloat() }
        val uncorrelated = LoopRegion(noise, noise.copyOf(), 0.0)
        assertEquals(0.0, AudioKickPhaseAligner.measureOffsetSec(out, uncorrelated, knots, 8.0, sampleRate))
    }

    @Test
    fun foldedHalfTimePairAppliesMixLagInSourceSpace() {
        // Incoming deck is folded to half-time: source advances 0.5 s per mix second. Its kick
        // train has a 0.2 s source period (0.4 s in the mix) and is 20 ms LATE in the mix.
        val mixBeatSec = 0.4
        val out = kickTrain(mixBeatSec, 0.0, 0.0, 8.5)
        val entrySec = 16.0
        val inn = kickTrain(0.2, 0.01, entrySec, 8.5)

        val frames = ArrayList<Double>()
        val outPositions = ArrayList<Double>()
        val inPositions = ArrayList<Double>()
        var t = 0.0
        while (t <= 8.2) {
            frames.add(t * sampleRate)
            outPositions.add(t)
            inPositions.add(entrySec + 0.5 * t)
            t += 0.1
        }
        val knots = DeckKnots(
            frames.toDoubleArray(), outPositions.toDoubleArray(),
            frames.toDoubleArray(), inPositions.toDoubleArray(),
            GridSource.CLOCK, GridSource.TRACKED, sampleRate,
        )
        val (plan, _) = straightPlan()
        val shiftedPlan = plan.copy(fold = 0.5, inn = plan.inn.copy(
            loopStart = entrySec, loopEnd = entrySec, bpm = 75.0, beatSec = 0.8,
        ))
        val shift = AudioKickPhaseAligner.alignIncomingKnots(shiftedPlan, LoopMix.Clock(shiftedPlan), knots, out, inn, sampleRate)
        // 20 ms of mix lag on a 0.5x source rate is a 10 ms source-space shift, never 20 ms.
        assertEquals(0.010, shift, 0.004, "folded pair must convert mix lag into source space")

        val aligned = DeckKnots(
            knots.outFrames, knots.outPositionsSec,
            knots.inFrames, knots.inPositionsSec.map { it + shift }.toDoubleArray(),
            knots.outGridSource, knots.inGridSource, knots.sampleRate,
        )
        val residualMix = AudioKickPhaseAligner.measureOffsetSec(out, inn, aligned, 8.0, sampleRate)
        assertTrue(abs(residualMix) < 0.010, "residual mix lag after folded correction was ${residualMix * 1000.0} ms")
    }

    @Test
    fun clampNeverPushesShiftedKnotsOutsideIncomingBuffer() {
        val (plan, clock) = straightPlan()
        val beatSec = 0.5
        val out = kickTrain(beatSec, 0.0, 0.0, 8.5)
        // Buffer stops 40 ms after the final knot: a +35 ms correction can only be partly applied.
        val inn = kickTrain(beatSec, 0.035, 0.0, 8.04)
        val knots = beatKnots(beatSec, 8.0)
        val inEnd = 8.04

        val shift = AudioKickPhaseAligner.alignIncomingKnots(plan, clock, knots, out, inn, sampleRate)
        assertTrue(shift > 0.0, "a positive correction must keep its sign under clamping")
        assertTrue(shift < 0.035, "shift $shift must be clamped by the buffer end")
        assertTrue(abs(shift - 0.01) < 0.003, "expected clamp near +10 ms, got ${shift * 1000.0} ms")
        for (position in knots.inPositionsSec) {
            val moved = position + shift
            assertTrue(moved >= inn.start && moved <= inEnd, "shifted knot $moved escaped [${inn.start}, $inEnd]")
        }

        // A buffer that cannot fit even the smallest positive shift must be left untouched.
        val shortFrames = (7.97 * sampleRate).toInt()
        val tight = LoopRegion(inn.left.copyOf(shortFrames), inn.right.copyOf(shortFrames), 0.0)
        assertEquals(
            0.0,
            AudioKickPhaseAligner.alignIncomingKnots(plan, clock, knots, out, tight, sampleRate),
            "clamp must not reverse or invent a correction when no room remains",
        )
    }
}
