package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.test.*

class NativeAcousticRepairTest {
    private fun track(id: String) = TrackAnalysisV3(trackId = id, durationMs = 180_000,
        analysisLevel = AnalysisLevel.FULL, bpm = 120.0, gridConfidence = .99f,
        beatsMs = (0L..180_000L step 500).toList(), downbeatsMs = (0L..180_000L step 2_000).toList(),
        energyCurve = List(180) { .8f }, perBeatSubBassRmsDb = List(361) { -18f })

    private fun request(level: DjLevel = DjLevel.CLUB) = PlannerRequest(4, track("a"), track("b"), djLevel = level, positionMs = 0)
    private fun plan(level: DjLevel = DjLevel.CLUB) = TransitionPlanV1(planId = "native", generation = 4,
        outTrackId = "a", inTrackId = "b", djLevel = level, geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = 120_000, frozenEntryMs = 0, swapDownbeatMs = 122_000, overlapDurationMs = 4_000,
        barDurationMs = 2_000, recipeId = if (level == DjLevel.FESTIVAL) "F5" else "S2", recipeName = "Native",
        recipeParams = mapOf("clubEngine" to 1.0),
        choreography = Vc108Choreography(if (level == DjLevel.FESTIVAL) DjTechnique.DOUBLE_DROP else DjTechnique.LR4_BASS_SWAP,
            beatMatched = true))

    /** Round-trip the exact native 16-double ABI rather than constructing a report. */
    private fun probe(plan: TransitionPlanV1, change: (Long, DoubleArray) -> Unit = { _, _ -> }): AcousticProbe {
        val packed = (-500L until plan.overlapDurationMs + 500 step 100).flatMap { time ->
            val flag = when { time < 0 -> -1.0; time >= plan.overlapDurationMs -> 1.0; else -> 0.0 }
            doubleArrayOf(time.toDouble(), 100.0, .2, .2, .01, .01, .1, .1, .1,
                .4, .4, 0.0, .1, -14.0, -1.0, flag).also { if (flag == 0.0) change(time, it) }.toList()
        }.toDoubleArray()
        return AcousticProbe(1_000, AcousticProbeWindow.decodeNative(packed), AcousticProbeSource.NATIVE_PCM)
    }

    @Test fun activeDrumsWithoutLagEvidenceAreUnavailable() {
        val p = plan()
        val r = AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ -> probe(p) { _, row -> row[11] = Double.NaN } })
        assertFalse(r.passed)
        assertEquals(AcousticProbeSource.NATIVE_PCM, r.source)
        assertEquals(setOf(AcousticGate.G5_KICK_LOCK), r.unavailableEvidence)
        assertEquals(AcousticVerdict.NO_PROBE, r.verdict)
        assertFalse("kickLagMs" in r.metrics)
    }

    @Test fun beatlessNativeAndNonBeatmatchedBridgeExplicitlyHaveNoKickObligation() {
        for (bridge in listOf(false, true)) {
            val p = plan().let { if (bridge) it.copy(choreography = it.choreography!!.copy(beatMatched = false)) else it }
            val r = AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ -> probe(p) { _, row ->
                row[11] = Double.NaN
                if (!bridge) { row[9] = 0.0; row[10] = 0.0 }
            } })
            assertTrue(r.passed)
            assertTrue(r.unavailableEvidence.isEmpty())
            assertEquals(0.0, r.metrics.getValue("kickLockApplicable"))
            assertFalse("kickLagMs" in r.metrics)
        }
    }

    @Test fun baselineUsesAllThreePointTwoSecondsAndAcceptsOneActualContextSide() {
        val p = plan()
        val full = probe(p).let { source -> source.copy(windows =
            (-3200L until 0 step 100).map { time -> source.windows.first().copy(startFrame = time,
                summedLufs = if (time < -500) -14.0 else -30.0) } + source.windows.filter { it.contextFlag == 0.0 }) }
        val r = AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ -> full })
        assertTrue(r.passed)
        assertTrue(r.metrics.getValue("preMixBaselineLufs") > -15)
        assertEquals(r.metrics.getValue("preMixBaselineLufs"), r.metrics.getValue("postMixBaselineLufs"))
    }

    @Test fun exactNativeThresholdsAndSustainedDurations() {
        val p = plan()
        fun gate(g: AcousticGate, change: (Long, DoubleArray) -> Unit) =
            AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ -> probe(p, change) }).gates.getValue(g)
        assertTrue(gate(AcousticGate.G2_DUAL_VOCAL) { t, r -> if (t < 400) { r[4] = .2; r[5] = .2 } })
        assertFalse(gate(AcousticGate.G2_DUAL_VOCAL) { t, r -> if (t < 500) { r[4] = .2; r[5] = .2 } })
        assertTrue(gate(AcousticGate.G3_SUB_BASS) { t, r -> if (t < 500) r[8] = .16 })
        assertFalse(gate(AcousticGate.G3_SUB_BASS) { t, r -> if (t < 600) r[8] = .16 })
        assertFalse(gate(AcousticGate.G3_SUB_BASS) { _, r -> r[8] = .06 })
        assertTrue(gate(AcousticGate.G3_SUB_BASS) { t, r -> if (t % 400 < 200) r[8] = .16 })
        assertTrue(gate(AcousticGate.G6_HARMONY) { t, r -> if (t < 1000) r[12] = .61 })
        assertFalse(gate(AcousticGate.G6_HARMONY) { t, r -> if (t < 1100) r[12] = .61 })
        assertTrue(gate(AcousticGate.G4_ENERGY) { _, r -> r[13] = -17.0; r[14] = -.95 })
        assertFalse(gate(AcousticGate.G4_ENERGY) { _, r -> r[13] = -17.01 })
        assertFalse(gate(AcousticGate.G4_ENERGY) { _, r -> r[13] = -11.49 })
        assertFalse(gate(AcousticGate.G4_ENERGY) { _, r -> r[14] = -.94 })
        assertTrue(gate(AcousticGate.G5_KICK_LOCK) { _, r -> r[11] = 15.0 })
        assertFalse(gate(AcousticGate.G5_KICK_LOCK) { _, r -> r[11] = -15.01 })
    }

    @Test fun energyUsesContextFlagsInsteadOfIntegratedTrackLoudness() {
        val req = request().let { it.copy(outTrack = it.outTrack.copy(integratedLufs = -30f),
            inTrack = it.inTrack.copy(integratedLufs = -30f)) }
        val p = plan()
        val report = AcousticMixVerifier.verify(req, p, AcousticProbeProvider { _, _ -> probe(p) })
        assertTrue(report.passed)
        assertEquals(-14.0, report.metrics.getValue("preMixBaselineLufs"), .00001)
        assertEquals(-14.0, report.metrics.getValue("postMixBaselineLufs"), .00001)
    }

    @Test fun shortPivotCannotHideAnEnergyHoleInItsRenderedRunOn() {
        val p = plan().copy(overlapDurationMs = 250)
        val extended = probe(plan()).let { full -> full.copy(windows = full.windows.map { window ->
            if (window.contextFlag == 0.0 && window.startFrame in 1_000..2_000) window.copy(summedLufs = -30.0) else window
        }) }
        val report = AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ -> extended })
        assertFalse(report.gates.getValue(AcousticGate.G4_ENERGY))
        assertTrue(report.metrics.getValue("energyDipLu") > 10)
    }

    @Test fun missingNativeContextCannotMasqueradeAsMeasuredPass() {
        val p = plan()
        val report = AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ ->
            probe(p).let { it.copy(windows = it.windows.filter { w -> w.contextFlag == 0.0 }) }
        })
        assertEquals(AcousticVerdict.NO_PROBE, report.verdict)
        assertEquals(setOf(AcousticGate.G4_ENERGY), report.unavailableEvidence)
    }

    @Test fun lateIncomingSpikeRepairsLocalGainWithoutReplacingSubtleCurvesOrExtendingRunOn() {
        val p = plan(DjLevel.SUBTLE).copy(overlapDurationMs = 600, recipeParams = emptyMap())
        val extended = probe(plan()).let { full -> full.copy(windows = full.windows.map { window ->
            if (window.contextFlag == 0.0 && window.startFrame >= 1000) window.copy(summedLufs = -10.7) else window
        }) }
        val report = AcousticMixVerifier.verify(request(DjLevel.SUBTLE), p, AcousticProbeProvider { _, _ -> extended })
        assertTrue(report.metrics.getValue("energySpikeAtMs") > p.overlapDurationMs)
        val repaired = assertNotNull(ArchetypeChoreographer.repair(request(DjLevel.SUBTLE), p, report, mutableListOf()))
        assertTrue(repaired.choreography!!.energyGain.any { it.mixMs > p.overlapDurationMs && it.gainDb < -1 })
        assertEquals(p.choreography!!.deckBAutoTrimDb, repaired.choreography!!.deckBAutoTrimDb)
        assertEquals(p.choreography!!.energyCompensationDb, repaired.choreography!!.energyCompensationDb)
        assertEquals(emptyMap(), repaired.recipeParams)
    }

    private fun repaired(req: PlannerRequest = request(), initial: TransitionPlanV1 = plan(),
        fixed: (TransitionPlanV1) -> Boolean, failure: (Long, DoubleArray) -> Unit): TransitionPlanV1 {
        var probes = 0
        val provider = AcousticProbeProvider { _, candidate ->
            probes++
            probe(candidate) { time, row -> if (!fixed(candidate)) failure(time, row) }
        }
        assertFalse(AcousticMixVerifier.verify(req, initial, provider).passed, "fixture must fail before repair")
        val result = AcousticMixVerifier.verifyWithRepair(req.copy(acousticProbeProvider = provider), initial)
        val report = assertNotNull(result.acousticVerification)
        assertTrue(report.passed, report.toString())
        assertEquals(AcousticProbeSource.NATIVE_PCM, report.source)
        assertTrue(report.unavailableEvidence.isEmpty())
        assertTrue(report.repairPasses in 1..3)
        assertTrue(probes >= 3, "initial failure and repaired execution must both be probed")
        return result
    }

    @Test fun g1MovesExitToActualFortyMillisecondBreath() {
        val req = request().let { it.copy(outTrack = it.outTrack.copy(breathPocketsMs = listOf(TimeRangeMs(126_000, 126_040)))) }
        val result = repaired(req, fixed = { it.frozenExitMs == 122_000L }) { _, r -> r[4] = .2 }
        assertEquals(122_000, result.frozenExitMs)
        assertTrue(result.acousticVerification!!.repairsApplied.any { it.startsWith("G1:") })
    }

    @Test fun g1AcceptsLyricEndAndRejectsShortBreath() {
        val p = plan()
        val provider = AcousticProbeProvider { _, _ -> probe(p) { _, r -> r[4] = .2 } }
        val req = request()
        assertFalse(AcousticMixVerifier.verify(req.copy(outTrack = req.outTrack.copy(
            breathPocketsMs = listOf(TimeRangeMs(123_990, 124_020)))), p, provider).gates.getValue(AcousticGate.G1_PHRASE))
        assertTrue(AcousticMixVerifier.verify(req.copy(outTrack = req.outTrack.copy(
            lyricSpans = listOf(LyricPhraseSpan(123_000, 124_000)))), p, provider).gates.getValue(AcousticGate.G1_PHRASE))
    }

    @Test fun g2UsesMosaikboxVocalRelayAndDrySourceHold() {
        val result = repaired(fixed = { (it.choreography?.incomingVocalDelayMs ?: 0) > 0 &&
            it.recipeParams.getValue("incomingHoldSec") > 0 }) { t, r -> if (t < 1_000) { r[4] = .2; r[5] = .2 } }
        assertTrue(result.choreography!!.outgoingVocalMuteMs!! < result.choreography!!.incomingVocalDelayMs)
    }

    @Test fun g3SnapsLinkedLaneTwentyOnSwapDownbeat() {
        val result = repaired(fixed = { it.choreography?.bassEdges?.singleOrNull()?.mixMs == 2_000L }) { _, r -> r[8] = .16 }
        val move = result.choreography!!
        val a = ClubEngineCurves(result, move).rackLanes(DeckTarget.OUT).first { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        val b = ClubEngineCurves(result, move).rackLanes(DeckTarget.IN).first { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        for (i in a.timesSec.indices) assertEquals(1f, a.values[i] * a.values[i] + b.values[i] * b.values[i], .00001f)
        assertTrue(1.99 in a.timesSec && 2.01 in a.timesSec)
    }

    @Test fun g3KeepsOnlyAvailableBassOpen() {
        val p = plan()
        val actions = mutableListOf<String>()
        val report = AcousticVerificationReport(AcousticGate.entries.associateWith { it != AcousticGate.G3_SUB_BASS },
            mapOf("outSubBassDbfs" to -15.0, "inSubBassDbfs" to -30.0), AcousticProbeSource.NATIVE_PCM, verdict = AcousticVerdict.FAILED)
        val fixed = assertNotNull(ArchetypeChoreographer.repair(request(), p, report, actions))
        assertEquals(DeckTarget.OUT, fixed.choreography!!.soleBassOwner)
        for (deck in DeckTarget.entries) {
            val lane = ClubEngineCurves(fixed, fixed.choreography!!).rackLanes(deck)
                .first { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
            assertTrue(lane.values.drop(1).dropLast(1).all { it == if (deck == DeckTarget.OUT) 1f else 0f })
            if (deck == DeckTarget.OUT) assertEquals(1f, lane.values.first())
            else assertEquals(1f, lane.values.last())
        }
    }

    @Test fun g4NativeHoleUsesMeasuredTimeGainWithoutChangingSourceGeometry() {
        val result = repaired(fixed = { it.choreography!!.energyGain.any { point -> point.gainDb > 0 } }) { _, r -> r[13] = -18.0 }
        assertEquals(plan().frozenExitMs, result.frozenExitMs)
        assertEquals(plan().overlapDurationMs, result.overlapDurationMs)
        assertEquals(0f, result.choreography!!.deckBAutoTrimDb)
    }

    @Test fun g4NativeSpikeUsesLocalAttenuationWithoutCreatingAnOverlapDip() {
        val result = repaired(fixed = { it.choreography!!.energyGain.any { point -> point.gainDb < 0 } }) { _, r -> r[13] = -10.0 }
        assertEquals(1, result.acousticVerification!!.repairPasses)
        assertEquals(0f, result.choreography!!.wetReturnDb)
        assertEquals(0.0, result.choreography!!.energyCompensationDb)
        assertEquals(plan().overlapDurationMs, result.overlapDurationMs)
    }

    @Test fun g5UsesExactMeasuredNegativeLagWithoutRounding() {
        val result = repaired(fixed = { it.choreography!!.incomingSourceNudgeMs == -17.375 }) { _, r -> r[11] = 17.375 }
        assertEquals(-17.375, result.choreography!!.incomingSourceNudgeMs)
    }

    @Test fun g5VariableDriftPivotsByMode() {
        for ((level, expected) in listOf(DjLevel.FESTIVAL to DjTechnique.LOOP_ROLL_DROP_SLAM,
            DjLevel.CLUB to DjTechnique.DUB_ECHO_FREEZE, DjLevel.SUBTLE to DjTechnique.CLEAN_PHRASE_HANDOVER)) {
            val result = repaired(request(level), plan(level), fixed = { it.choreography!!.technique == expected }) { time, r ->
                r[11] = if (time % 200 == 0L) 30.0 else -30.0
            }
            assertEquals(expected, result.choreography!!.technique)
        }
    }

    @Test fun g6CarvesMelodyAbove650HzBeforeOverlap() {
        val result = repaired(fixed = { it.choreography!!.melodySwap }) { _, r -> r[12] = .8 }
        val high = ClubEngineCurves(result, result.choreography!!).rackLanes(DeckTarget.OUT)
            .first { it.kind == Vc109LaneKind.LR4_HIGH_MID_GAIN }
        assertEquals(0f, high.values[high.timesSec.indexOf(.020)])
    }

    @Test fun persistentFestivalKickFailureStepsSidewaysWithoutBannedMoves() {
        val seen = mutableListOf<DjTechnique>()
        val req = request(DjLevel.FESTIVAL)
        val provider = AcousticProbeProvider { _, p ->
            seen += p.choreography!!.technique
            probe(p) { _, r -> r[11] = 35.0 }
        }
        val fixed = AcousticMixVerifier.verifyWithRepair(req, plan(DjLevel.FESTIVAL), provider)
        assertTrue(fixed.acousticVerification!!.passed)
        assertTrue(seen.contains(DjTechnique.STAGGERED_STEM_SHUFFLE))
        assertTrue(seen.contains(DjTechnique.DROP_SWAP) || seen.contains(DjTechnique.LOOP_ROLL_DROP_SLAM))
        for (move in seen) assertNull(ForbiddenFxGuard.modeRefusal(DjLevel.FESTIVAL, move.festivalRecipeId!!, move))
        assertTrue(fixed.acousticVerification!!.repairPasses <= 3)
    }

    @Test fun persistentlyFailingHarmonyNeverDegradesFestival() {
        val seen = mutableSetOf<DjTechnique>()
        val fixed = AcousticMixVerifier.verifyWithRepair(request(DjLevel.FESTIVAL), plan(DjLevel.FESTIVAL), AcousticProbeProvider { _, p ->
            seen += p.choreography!!.technique
            probe(p) { _, row -> row[12] = .9 }
        })
        assertFalse(fixed.acousticVerification!!.passed)
        assertTrue(seen.size >= 2)
        assertTrue(seen.all { it.festivalRecipeId != null })
    }
}
