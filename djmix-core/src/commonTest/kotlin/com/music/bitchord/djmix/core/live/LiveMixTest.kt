package com.music.bitchord.djmix.core.live

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LiveMixTest {
    private fun track(
        bpm: Double,
        durationSec: Double = 240.0,
        firstBeat: Double = 0.5,
        outro: Double? = null,
        introEnd: Double? = null,
        vocals: List<ClosedFloatingPointRange<Double>> = emptyList(),
        confident: Boolean = true,
    ): LiveTrack {
        val p = 60.0 / bpm
        val beats = generateSequence(firstBeat) { it + p }.takeWhile { it < durationSec - 0.1 }.toList()
        return LiveTrack(durationSec, bpm, beats, downbeatIndex = 0, gridConfident = confident,
            outroStartSec = outro, introEndSec = introEnd, vocalSpans = vocals)
    }

    private fun near(expected: Double, actual: Double, tol: Double, what: String) =
        assertTrue(abs(expected - actual) <= tol, "$what: expected $expected, got $actual")

    @Test
    fun closeTemposBlendOnPhraseLinesAndLandBsMainSection() {
        val a = track(124.0, outro = 200.0)
        val b = track(126.0, introEnd = 0.5 + 32 * 4 * 60.0 / 126.0) // intro = 32 bars
        val plan = LivePlanner.plan(a, b, aNow = 150.0)
        assertEquals(LiveStyle.BLEND, plan.style, plan.reason)
        near(124.0 / 126.0, plan.ratio, 1e-9, "ratio")
        assertEquals(16, plan.bars)
        val ca = BeatClock(a)
        // Start and end on bar lines of A, start on a 4-bar phrase line.
        val sb = ca.beatAt(plan.startA)
        near(Math.rint(sb), sb, 1e-6, "start on beat")
        assertTrue(Math.rint(sb).toInt() % 16 == 0, "start on 4-bar phrase, beat=$sb")
        assertTrue(plan.endA <= a.end, "blend ends before A runs out")
        // B's intro end lands exactly when A leaves.
        near(b.introEndSec!!, plan.targetPositionB(plan.endA), 1e-6, "landing")
    }

    @Test
    fun targetPositionAdvancesAtTheTempoRatio() {
        val a = track(120.0, outro = 180.0)
        val b = track(125.0)
        val plan = LivePlanner.plan(a, b, aNow = 100.0)
        val t0 = plan.startA + 1.0
        val db = plan.targetPositionB(t0 + 2.0) - plan.targetPositionB(t0)
        // B covers its beats faster (it is faster), so B track time per A second = ratio^-1... B at speed ratio.
        near(2.0 * plan.ratio, db, 1e-6, "B seconds per 2 A seconds")
    }

    @Test
    fun halfTimePairsFoldInsteadOfStretching() {
        val a = track(87.0, outro = 190.0)
        val b = track(174.0)
        assertEquals(2.0, LivePlanner.bestFold(87.0, 174.0) * 0 + LivePlanner.bestFold(174.0, 87.0))
        val plan = LivePlanner.plan(a, b, aNow = 120.0)
        assertEquals(LiveStyle.BLEND, plan.style, plan.reason)
        assertEquals(0.5, plan.fold)
        near(1.0, plan.ratio, 1e-9, "ratio")
    }

    @Test
    fun doubleTimeBAdvancesTwoBeatsPerABeat() {
        val a = track(87.0, outro = 190.0)
        val b = track(174.0)
        val plan = LivePlanner.plan(a, b, aNow = 120.0)
        val ca = BeatClock(a); val cb = BeatClock(b)
        val t0 = plan.startA + 0.3
        val aBeat = ca.beatAt(t0)
        val dB = cb.beatAt(plan.targetPositionB(ca.timeAt(aBeat + 4))) - cb.beatAt(plan.targetPositionB(t0))
        near(8.0, dB, 1e-6, "B beats per 4 A beats")
    }

    @Test
    fun tenPercentGapMeetsInTheMiddleInsteadOfCutting() {
        val a = track(120.0, outro = 200.0)
        val b = track(132.0)
        val plan = LivePlanner.plan(a, b, aNow = 140.0)
        assertEquals(LiveStyle.BLEND, plan.style, plan.reason)
        assertTrue(abs(plan.speedA - 1.0) <= 0.06 && abs(plan.ratio - 1.0) <= 0.06, "A x${plan.speedA} B x${plan.ratio}")
        near(120.0 * plan.speedA, 132.0 * plan.ratio, 1e-6, "shared tempo")
        // A eases there before the blend and holds it through the blend.
        near(1.0, plan.controlsAt(plan.approachStartA - 0.1).speedA, 1e-9, "A before approach")
        near(plan.speedA, plan.controlsAt(plan.startA).speedA, 1e-9, "A at blend start")
        assertTrue(plan.startA - plan.approachStartA >= 2 * 4 * 60.0 / 120.0, "approach >= 2 bars")
    }

    @Test
    fun echoCutHasNoStepsExceptBsDropAttack() {
        val a = track(100.0, outro = 200.0)
        val b = track(140.0)
        val plan = LivePlanner.plan(a, b, aNow = 150.0)
        assertEquals(LiveStyle.ECHO_CUT, plan.style)
        var t = plan.endA - 2.0
        while (t < plan.endA + 1.0) {
            val c0 = plan.controlsAt(t); val c1 = plan.controlsAt(t + 0.01)
            assertTrue(abs(c1.a.gain - c0.a.gain) < 0.2f, "A step at $t")
            t += 0.002
        }
        assertTrue(plan.controlsAt(plan.endA + 0.05).b.gain > 0.99f)
    }

    @Test
    fun farTemposEchoCutOnADownbeat() {
        val a = track(100.0, outro = 200.0)
        val b = track(128.0)
        val plan = LivePlanner.plan(a, b, aNow = 150.0)
        assertEquals(LiveStyle.ECHO_CUT, plan.style)
        val ca = BeatClock(a)
        val eb = ca.beatAt(plan.endA)
        near(Math.rint(eb), eb, 1e-6, "cut on a beat")
        assertTrue(ca.isDownbeat(Math.rint(eb).toInt()), "cut on a downbeat")
        val c = plan.controlsAt(plan.endA + 0.05)
        assertTrue(c.a.gain < 1e-6f, "A silent after the cut")
        assertTrue(c.b.gain > 0.999f, "B in after its attack")
    }

    @Test
    fun blendGainsAndBassSwap() {
        val a = track(124.0, outro = 200.0)
        val b = track(124.0)
        val plan = LivePlanner.plan(a, b, aNow = 150.0)
        val start = plan.controlsAt(plan.startA)
        assertEquals(1f, start.a.gain); assertEquals(0f, start.b.gain)
        assertEquals(1f, start.a.bass); assertEquals(0f, start.b.bass)
        val beforeSwap = plan.controlsAt(plan.swapA - 0.01)
        assertTrue(beforeSwap.b.bass < 0.01f && beforeSwap.a.bass > 0.99f)
        val afterSwap = plan.controlsAt(plan.swapA + 60.0 / 124.0 + 0.01)
        assertTrue(afterSwap.b.bass > 0.99f && afterSwap.a.bass < 0.01f)
        assertTrue(afterSwap.handedOver)
        val end = plan.controlsAt(plan.endA)
        assertTrue(end.a.gain < 0.01f && end.b.gain > 0.99f && end.done)
        // Gains never jump: scan the blend in 10 ms steps.
        var prev = plan.controlsAt(plan.startA - 0.5)
        var t = plan.startA - 0.5
        while (t < plan.endA + 0.5) {
            val c = plan.controlsAt(t)
            assertTrue(abs(c.a.gain - prev.a.gain) < 0.02f && abs(c.b.gain - prev.b.gain) < 0.02f, "gain step at $t")
            prev = c; t += 0.01
        }
    }

    @Test
    fun clashingVocalsShortenTheBlend() {
        val a = track(124.0, outro = 200.0, vocals = listOf(150.0..240.0))
        val b = track(124.0, vocals = listOf(0.0..240.0))
        val plan = LivePlanner.plan(a, b, aNow = 150.0, preferBars = 32)
        assertEquals(8, plan.bars, plan.reason)
    }

    @Test
    fun tooLateStillProducesAMusicalCut() {
        val a = track(124.0, durationSec = 200.0)
        val b = track(124.0)
        val plan = LivePlanner.plan(a, b, aNow = 197.0)
        assertTrue(plan.endA <= 200.0 + 2.0)
        assertEquals(LiveStyle.ECHO_CUT, plan.style)
    }

    @Test
    fun phaseLockConvergesWithoutAudibleTrim() {
        val a = track(124.0, outro = 200.0)
        val b = track(126.0)
        val plan = LivePlanner.plan(a, b, aNow = 150.0)
        val lock = PhaseLock()
        // B started 40 ms late; simulate 50 ms ticks.
        var aT = plan.startA
        var bT = plan.targetPositionB(aT) - 0.040
        var speed: Double
        repeat(200) {
            speed = lock.speedFor(plan.ratio, plan.targetPositionB(aT), bT)
            assertTrue(abs(speed / plan.ratio - 1.0) <= 0.02 + 1e-9)
            aT += 0.05
            bT += 0.05 * speed
        }
        assertTrue(abs(lock.lastErrorSec) < 0.005, "residual ${lock.lastErrorSec}")
    }
}
