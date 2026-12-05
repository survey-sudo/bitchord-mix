package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.playback.smart.EnergySample
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TransitionStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairOverlapSafetyTest {

    @Test
    fun measuredP90TrimsEitherLouderFaderAndLeavesSoloEndpointsAtUnity() {
        val louder = analyzed(86.0).copy(loudSectionP90Lufs = -8f)
        val quieter = analyzed(126.0).copy(loudSectionP90Lufs = -14f)
        val forward = resolve(louder, quieter, failedPlan = plan()).loudnessTrimDb
        val reverse = resolve(quieter, louder, failedPlan = plan()).loudnessTrimDb
        assertEquals(6f, forward, 1e-6f)
        assertEquals(-6f, reverse, 1e-6f)
        assertEquals(0.5011872f, MatchedLoudnessHandover.faderTrim(forward, 0.5f, incoming = false), 1e-6f)
        assertEquals(0.5011872f, MatchedLoudnessHandover.faderTrim(reverse, 0.5f, incoming = true), 1e-6f)
        assertEquals(1f, MatchedLoudnessHandover.faderTrim(forward, 0.5f, incoming = true), 0f)
        assertEquals(1f, MatchedLoudnessHandover.faderTrim(forward, 0f, incoming = false), 0f)
        assertEquals(1f, MatchedLoudnessHandover.faderTrim(reverse, 1f, incoming = true), 0f)
    }

    @Test
    fun survivorGainReturnsFromItsCurrentLevelWithoutASnap() {
        assertEquals(0.4f, survivorRecoveryGain(0.4f, 0), 0f)
        assertTrue(survivorRecoveryGain(0.4f, 10) in 0.4f..0.45f)
        assertTrue(survivorRecoveryGain(0.4f, 50) < 1f)
        assertEquals(0.7f, survivorRecoveryGain(0.4f, 60), 1e-6f)
        assertEquals(1f, survivorRecoveryGain(0.4f, 120), 0f)
    }

    @Test
    fun eightySixToOneTwentySixWithFailedPlanIsMatchedLoudnessCrossfade() {
        val outgoing = analyzed(bpm = 86.0, key = "E")
        val incoming = analyzed(bpm = 126.0, key = "C#")
        val verdict = PairOverlapSafetyPredicate.evaluate(outgoing, incoming, bothAnalyzed = true, coarseDecline = false)
        assertTrue(verdict.forbidsUnbeatmatchedOverlap)
        assertTrue(verdict.reasons.contains(PairOverlapVerdict.FOLDED_TEMPO))
        assertTrue(verdict.foldedTempoDelta > 0.04)

        val failedPlan = plan(overlapDurationMs = 16_000L)
        val decision = resolve(outgoing, incoming, failedPlan = failedPlan)
        // vc110: never a 250 ms jump-cut. The fallback is a real 2.5–4.0 s bounded
        // crossfade with the pair's loudness difference measured into the plan.
        assertTrue(decision.matchedLoudnessCrossfade)
        assertTrue(decision.overlapMs in MatchedLoudnessHandover.MIN_CROSSFADE_MS..MatchedLoudnessHandover.MAX_CROSSFADE_MS)
        assertEquals(decision.overlapMs, decision.simultaneousBeatOverlapMs)
        assertEquals(MatchedLoudnessHandover.MODE, decision.mode)
        assertEquals(MatchedLoudnessHandover.MODE, decision.plan.mixSummary)
        assertEquals(TransitionStyle.DJ_FILTER, decision.plan.transitionStyle)
        assertEquals(com.music.bitchord.playback.smart.FilterTransitionVariant.DECLINE, decision.plan.filterVariant)
        assertEquals(1.0, decision.plan.incomingPlaybackRate, 0.0)
        assertEquals(1.0, decision.plan.outgoingPlaybackRate, 0.0)
        assertEquals(0.0, decision.plan.beatSeconds, 0.0)
        assertFalse(decision.plan.phaseLock)
        assertTrue(decision.plan.policyReasons.contains(MatchedLoudnessHandover.MODE_FLAG))
        assertTrue(decision.plan.policyReasons.any { it == "overlapMs=${decision.overlapMs}" })
        assertEquals(0f, decision.loudnessTrimDb, 1e-3f)
    }

    @Test
    fun unsafePairsForbidEqualPowerOverlap() {
        val closeOut = analyzed(120.0)
        val closeIn = analyzed(123.0)
        assertForbidsEqualPower(unanalyzed(), unanalyzed(), bothAnalyzed = false, label = "unanalyzed")
        assertForbidsEqualPower(closeOut, closeIn, bothAnalyzed = true, coarseDecline = true, label = "coarse decline")
        assertForbidsEqualPower(analyzed(100.0), analyzed(140.0), bothAnalyzed = true, label = "folded delta")
        assertForbidsEqualPower(percussion(120.0, tail = true), percussion(122.0, tail = false), bothAnalyzed = true, label = "dual drums")
        assertForbidsEqualPower(vocals(120.0, tail = true), vocals(122.0, tail = false), bothAnalyzed = true, label = "dual vocals")
    }

    @Test
    fun halfTimeFoldIsNotATempoClashAndClosePairsStayEvaluated() {
        val doubled = PairOverlapSafetyPredicate.foldedTempoDelta(86.0, 172.0)
        assertTrue(doubled <= 0.04)
        val half = resolve(analyzed(86.0), analyzed(172.0), failedPlan = plan())
        assertFalse(half.matchedLoudnessCrossfade)
        assertEquals(TransitionStyle.DJ_BLEND, half.plan.transitionStyle)

        val compatible = resolve(analyzed(120.0), analyzed(123.0), failedPlan = plan())
        assertFalse("compatible pair must stay on the classic evaluator", compatible.matchedLoudnessCrossfade)
        assertEquals(TransitionStyle.DJ_BLEND, compatible.plan.transitionStyle)
        assertTrue(compatible.plan.incomingPlaybackRate in 0.94..1.09)

        val exactlyFourPercent = PairOverlapSafetyPredicate.foldedTempoDelta(100.0, 104.0)
        assertTrue(exactlyFourPercent <= 0.04 + 1e-6)
        val onTheLine = resolve(analyzed(100.0), analyzed(104.0), failedPlan = null)
        assertFalse(onTheLine.matchedLoudnessCrossfade)
    }

    @Test
    fun trailingSilenceTrimsTheReleaseAndIncomingDeadAirIsSkipped() {
        val times = (90..100).map { it.toDouble() }
        val outgoing = analyzed(90.0).copy(
            duration = 100.0,
            contentEndTime = 100.0,
            energyCurve = times.map { time ->
                EnergySample(time, if (time <= 98.0) -12.0 else -60.0)
            },
        )
        val incoming = analyzed(92.0).copy(
            duration = 100.0,
            audibleStartTime = 0.0,
            mixInTime = 4.0,
            energyCurve = listOf(
                EnergySample(0.0, -70.0),
                EnergySample(1.0, -60.0),
                EnergySample(2.5, -10.0),
                EnergySample(4.0, -8.0),
            ),
        )
        val decision = resolve(
            outgoing.copy(bpm = 86.0, beatInterval = 60.0 / 86.0),
            incoming.copy(bpm = 126.0, beatInterval = 60.0 / 126.0),
            failedPlan = plan(overlapDurationMs = 12_000L),
        )
        assertTrue(decision.matchedLoudnessCrossfade)
        assertEquals(98_000L, decision.outEndMs)
        assertEquals(2_500L, decision.inCueMs)
        assertTrue(decision.overlapMs in MatchedLoudnessHandover.MIN_CROSSFADE_MS..MatchedLoudnessHandover.MAX_CROSSFADE_MS)
        assertEquals(decision.outEndMs - decision.overlapMs, decision.startMs)
    }

    private fun assertForbidsEqualPower(
        outgoing: TrackAnalysis,
        incoming: TrackAnalysis,
        bothAnalyzed: Boolean,
        coarseDecline: Boolean = false,
        label: String,
    ) {
        val verdict = PairOverlapSafetyPredicate.evaluate(outgoing, incoming, bothAnalyzed, coarseDecline)
        assertTrue("$label should forbid", verdict.forbidsUnbeatmatchedOverlap)
        val decision = resolve(outgoing, incoming, bothAnalyzed, coarseDecline, failedPlan = plan())
        assertTrue("$label must take the matched-loudness crossfade", decision.matchedLoudnessCrossfade)
        assertEquals("$label keeps the bounded-decline carve", TransitionStyle.DJ_FILTER, decision.plan.transitionStyle)
        assertTrue(decision.overlapMs in MatchedLoudnessHandover.MIN_CROSSFADE_MS..MatchedLoudnessHandover.MAX_CROSSFADE_MS)
    }

    private fun resolve(
        outgoing: TrackAnalysis,
        incoming: TrackAnalysis,
        bothAnalyzed: Boolean = true,
        coarseDecline: Boolean = false,
        failedPlan: TransitionPlanV1?,
    ) = resolveNonNativeFallback(
        outgoing = outgoing,
        incoming = incoming,
        bothAnalyzed = bothAnalyzed,
        coarseDecline = coarseDecline,
        recoveryRequired = false,
        durationMs = 200_000L,
        nextDurationMs = 200_000L,
        failedPlan = failedPlan,
        configuredFadeMs = 6_000L,
        reason = "renderer_unavailable",
    )

    private fun plan(overlapDurationMs: Long = 16_000L) = TransitionPlanV1(
        planId = "failed",
        generation = 1L,
        outTrackId = "out",
        inTrackId = "in",
        djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.BRIDGE,
        frozenExitMs = 180_000L,
        frozenEntryMs = 20_000L,
        swapDownbeatMs = 180_000L,
        overlapDurationMs = overlapDurationMs,
        barDurationMs = 2_000L,
        recipeId = "C1",
        recipeName = "failed",
    )

    private fun analyzed(bpm: Double, key: String = "8A") = TrackAnalysis(
        status = TrackAnalysis.STATUS_READY,
        quality = TrackAnalysis.QUALITY_FULL,
        trackId = "t-$bpm",
        duration = 200.0,
        bpm = bpm,
        beatInterval = 60.0 / bpm,
        beatConfidence = 0.95,
        key = key,
        keyConfidence = 0.9,
        contentEndTime = 198.0,
        audibleStartTime = 0.4,
        downbeats = List(16) { it * (240.0 / bpm) },
    )

    private fun unanalyzed() = TrackAnalysis(trackId = "blank", duration = 200.0)

    private fun percussion(bpm: Double, tail: Boolean): TrackAnalysis {
        val samples = mutableListOf<EnergySample>()
        var time = 0.0
        var step = 0
        while (time <= 200.0) {
            val inWindow = if (tail) time in 190.0..198.0 else time in 0.0..8.0
            val energy = when {
                inWindow && step % 2 == 0 -> 1.0
                inWindow -> 0.12
                else -> 0.01
            }
            samples += EnergySample(time, energy)
            time += 0.25
            step++
        }
        return analyzed(bpm).copy(lowEnergyCurve = samples)
    }

    private fun vocals(bpm: Double, tail: Boolean): TrackAnalysis {
        val curve = (0..200).map { EnergySample(it.toDouble(), 0.4) }
        val mask = curve.map { sample ->
            val sung = if (tail) sample.time >= 190.0 else sample.time <= 8.0
            if (sung) 0.8 else 0.02
        }
        return analyzed(bpm).copy(energyCurve = curve, vocalActivityMask = mask)
    }
}
