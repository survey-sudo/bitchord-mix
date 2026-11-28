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
