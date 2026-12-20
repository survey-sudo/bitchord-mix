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
        barDurationMs = 2_000, recipeId = if (level == DjLevel.FESTIVAL) "F8" else "S2", recipeName = "Native",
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
        val windows = AcousticProbeWindow.decodeNative(packed)
        val controls = windows.filter { it.contextFlag == 0.0 }.flatMap { window ->
            listOf(window.copy(contextFlag = 2.0, summedLufs = -14.0, truePeakDbtp = -1.0),
                window.copy(contextFlag = 3.0, summedLufs = -14.0, truePeakDbtp = -1.0))
        }
        return AcousticProbe(1_000, windows + controls, AcousticProbeSource.NATIVE_PCM)
    }

    @Test fun incomingAnalysisClockFollowsQuantizedTeaserAndRelease() {
        val p = plan().let { it.copy(frozenEntryMs = 8_000, overlapDurationMs = 20_000,
            recipeParams = it.recipeParams + ("incomingHoldSec" to 10.0),
            choreography = it.choreography!!.copy(approachSeconds = 2.0, incomingRate = 1.1,
                incomingLoopStartSec = 8.0, incomingLoopEndSec = 12.0,
                incomingLoopStartMixSec = 2.0, incomingLoopReleaseMixSec = 10.0)) }
        // Native consumes two complete four-second loops in the eight-second
        // teaser, then runs forward from the loop END, not the frozen cue.
        assertEquals(8_000, p.incomingAt(2_000.0))
        assertEquals(9_000, p.incomingAt(3_000.0))
        assertEquals(9_000, p.incomingAt(7_000.0))
        assertEquals(12_000, p.incomingAt(10_000.0))
        assertEquals(13_100, p.incomingAt(11_000.0))
    }

    @Test fun envelopeProbeReadsLocalLoudnessAndSubBassAndHandlesMissingCurves() {
        val baseline = request()
        val observed = baseline.copy(outTrack = baseline.outTrack.copy(integratedLufs = -14f,
            shortTermLufsCurve = List(178) { if (it >= 118) -21f else -14f },
            perBeatSubBassRmsDb = List(361) { if (it >= 240) -32f else -18f }))
        val frozen = plan()
        fun atStart(input: PlannerRequest) = EnvelopeAcousticProbeProvider.probe(input, frozen)
            .windows.first { it.startFrame == 0L }
        val normal = atStart(baseline)
        val local = atStart(observed)
        assertTrue(local.outgoingDryRms < normal.outgoingDryRms)
        assertTrue(local.outgoingSubBassRms < normal.outgoingSubBassRms)
        val missing = atStart(baseline.copy(outTrack = baseline.outTrack.copy(perBeatSubBassRmsDb = emptyList())))
        assertEquals(normal.outgoingDryRms, missing.outgoingDryRms)
        assertTrue(missing.outgoingSubBassRms < normal.outgoingSubBassRms)
    }

    @Test fun incomingAnalysisClockMatchesExistingCompilerNudgeRampWithoutMovingTheCue() {
        val p = plan().let { it.copy(frozenEntryMs = 8_000,
            recipeParams = it.recipeParams + ("incomingHoldSec" to 2.0),
            choreography = it.choreography!!.copy(incomingSourceNudgeMs = 20.0)) }
        assertEquals(8_000, p.incomingAt(2_000.0))
        assertEquals(8_090, p.incomingAt(2_100.0))
        assertEquals(8_280, p.incomingAt(2_300.0))
    }

    @Test fun matchedDropSwapTeaserRunsForwardToTheDetectedDrop() {
        val incoming = track("b").copy(
            vocalPresence50fps = List(9_000) { if (it < 100) .9f else 0f },
            structure = SongStructureV3(
                drops = listOf(DropEventV3(24_000)),
                sections = listOf(StructureSectionV3(4_000, 24_000, type = SectionType.INSTRUMENTAL, energy = .8f, loopable = true)),
                phrases = listOf(PhraseBoundaryV3(14_000, 7)),
            ),
        )
        val input = request(DjLevel.FESTIVAL).copy(inTrack = incoming,
            preferNoStemVariant = true)
        val selected = assertNotNull(PairPlanner.planPortfolio(input).winner)
        val move = assertNotNull(selected.choreography)
        assertEquals(DjTechnique.DROP_SWAP, move.technique)
        assertNotNull(move.incomingLoopStartSec)
        val swap = (selected.swapDownbeatMs - selected.frozenExitMs).toDouble()
        assertEquals(24_000.0, selected.incomingAt(swap).toDouble(), 40.0,
            "The whole teaser must release far enough before the drop for native run-on to reach it at the swap")
    }

    @Test fun kickLockUsesTheGridInsteadOfRawDrumOnsetLag() {
        val p = plan()
        val r = AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ -> probe(p) { _, row -> row[11] = Double.NaN } })
        assertTrue(r.passed)
        assertEquals(AcousticProbeSource.NATIVE_PCM, r.source)
        assertFalse(AcousticGate.G5_KICK_LOCK in r.unavailableEvidence)
        assertEquals(0.0, r.metrics.getValue("kickLagMs"))
    }

    @Test fun nonBeatmatchedBridgeHasNoKickObligation() {
        val p = plan().let { it.copy(choreography = it.choreography!!.copy(beatMatched = false)) }
        val r = AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ -> probe(p) { _, row ->
            row[11] = 90.0
        } })
        assertTrue(r.passed)
        assertEquals(setOf(AcousticGate.G2_DUAL_VOCAL), r.unavailableEvidence)
        assertEquals(0.0, r.metrics.getValue("kickLockApplicable"))
        assertFalse("kickLagMs" in r.metrics)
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
        val p = plan().copy(requiredStems = DeckTarget.entries.map { DeckStemRequirement(it, StemKind.VOCALS) }.toSet())
        fun report(change: (Long, DoubleArray) -> Unit) =
            AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ -> probe(p, change) })
        fun gate(g: AcousticGate, change: (Long, DoubleArray) -> Unit) = report(change).gates.getValue(g)
        assertTrue(gate(AcousticGate.G2_DUAL_VOCAL) { t, r -> if (t < 400) { r[4] = .2; r[5] = .2 } })
        assertFalse(gate(AcousticGate.G2_DUAL_VOCAL) { t, r -> if (t < 500) { r[4] = .2; r[5] = .2 } })
        assertTrue(gate(AcousticGate.G3_SUB_BASS) { t, r -> if (t < 500) r[8] = .16 })
        assertFalse(gate(AcousticGate.G3_SUB_BASS) { t, r -> if (t < 600) r[8] = .16 })
        assertFalse(gate(AcousticGate.G3_SUB_BASS) { _, r -> r[8] = .06 })
        assertTrue(gate(AcousticGate.G3_SUB_BASS) { t, r -> if (t % 400 < 200) r[8] = .16 })
        assertTrue(gate(AcousticGate.G6_HARMONY) { t, r -> if (t < 1000) r[12] = .61 })
        assertFalse(gate(AcousticGate.G6_HARMONY) { t, r -> if (t < 1100) r[12] = .61 })
        assertTrue(report { _, row -> row[13] = -21.49; row[14] = -.95 }.passed)
        assertTrue(report { _, row -> row[13] = -9.51 }.passed)
        for ((defect, change) in listOf<Pair<AcousticHardDefect, (DoubleArray) -> Unit>>(
            AcousticHardDefect.ENERGY_HOLE to { it[13] = -21.51 },
            AcousticHardDefect.ENERGY_JUMP to { it[13] = -9.49 },
            AcousticHardDefect.CLIPPING to { it[14] = -.94 },
            AcousticHardDefect.NON_FINITE_PCM to { it[14] = Double.NaN },
        )) {
            val result = report { _, row -> change(row) }
            assertEquals(setOf(defect), result.hardDefects)
            assertFalse(result.passed)
        }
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

    @Test fun differentFuturePassageCannotManufactureAnEnergyVeto() {
        val p = plan()
        val report = AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ ->
            probe(p).let { source -> source.copy(windows = source.windows.map { window ->
                if (window.contextFlag == -1.0 || window.contextFlag == 1.0) window.copy(summedLufs = -3.0) else window
            }) }
        })
        assertTrue(report.passed)
        assertEquals(-3.0, report.metrics.getValue("postMixBaselineLufs"), .00001)
        assertEquals(0.0, report.metrics.getValue("energyDipLu"), .00001)
        assertTrue(report.metrics.getValue("sourceAlignedEnergyWindows") > 0)
    }

    @Test fun arrivalTrimUsesTheActualIncomingPassageRatherThanTrackP90() {
        val p = plan()
        val report = AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ ->
            probe(p).let { source -> source.copy(windows = source.windows.map { window ->
                if (window.contextFlag == 3.0) window.copy(summedLufs = -8.0) else window
            }) }
        })
        assertEquals(-6f, report.recommendedDeckBAutoTrimDb)
        assertEquals(6.0, report.metrics.getValue("arrivalSourceLevelDeltaLu"), .00001)
    }

    @Test fun sourceMatchedMusicalImpactIsNotAnUnexplainedMasterJump() {
        val p = plan()
        val report = AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ ->
            probe(p).let { source -> source.copy(windows = source.windows.map { window ->
                if (window.contextFlag in listOf(0.0, 2.0, 3.0))
                    window.copy(summedLufs = if (window.startFrame < 2_000) -22.0 else -14.0) else window
            }) }
        })
        assertTrue(report.passed, report.toString())
        assertEquals(0.0, report.metrics.getValue("localExcessStepLu"), .00001)
    }

    @Test fun calibrationRequiresFreshSafePcmAndFailedReprobeRestoresOriginal() {
        val initial = plan()
        for (available in listOf(true, false)) {
            var probes = 0
            val result = AcousticMixVerifier.verifyWithRepair(request(), initial, AcousticProbeProvider { _, candidate ->
                probes++
                if (probes == 1) probe(candidate) { time, row -> if (time in 1_000..2_000) row[13] = -23.0 }
                else if (available) probe(candidate) else null
            })
            assertEquals(2, probes)
            val report = assertNotNull(result.acousticVerification)
            if (available) {
                assertEquals(AcousticVerdict.REPAIRED, report.verdict)
                assertTrue(report.hardDefects.isEmpty())
            } else {
                assertEquals(initial.choreography, result.choreography)
                assertTrue(AcousticHardDefect.ENERGY_HOLE in report.hardDefects)
                assertEquals(AcousticVerdict.FAILED, report.verdict)
            }
        }
    }

    @Test fun measuredEnergyHoleIsReportedButNeverVetoesAdmission() {
        // Controls are raw, unfiltered sources, so a planned filter carve reads as a hole; vc149 phones
        // refused planned mixes and their floors on it. The defect stays reported for repair and ranking.
        val p = plan()
        val measured = AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ ->
            probe(p) { _, row -> row[13] = -23.0 }
        })
        assertTrue(AcousticHardDefect.ENERGY_HOLE in measured.hardDefects)
        assertTrue(NativeSessionAdmissionDecision.of(measured).admitted)
    }

    @Test fun calibrationCannotClaimRepairWhenFinalEnergyControlsDisappear() {
        val initial = plan()
        var probes = 0
        val result = AcousticMixVerifier.verifyWithRepair(request(), initial, AcousticProbeProvider { _, candidate ->
            if (++probes == 1) probe(candidate) { _, row -> row[13] = -23.0 }
            else probe(candidate).let { it.copy(windows = it.windows.filter { w -> w.contextFlag == 0.0 }) }
        })
        assertEquals(2, probes)
        assertEquals(initial.choreography, result.choreography)
        assertEquals(AcousticVerdict.FAILED, result.acousticVerification?.verdict)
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

    @Test fun missingNativeContextDoesNotVetoOtherwiseSafePcm() {
        val p = plan()
        val report = AcousticMixVerifier.verify(request(), p, AcousticProbeProvider { _, _ ->
            probe(p).let { it.copy(windows = it.windows.filter { w -> w.contextFlag == 0.0 }) }
        })
        assertTrue(report.passed)
        assertTrue(AcousticGate.G4_ENERGY in report.unavailableEvidence)
        assertTrue(report.hardDefects.isEmpty())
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

    private fun assertAdvisory(gate: AcousticGate, req: PlannerRequest = request(), initial: TransitionPlanV1 = plan(),
        warning: (Long, DoubleArray) -> Unit = { _, _ -> }) {
        var probes = 0
        val provider = AcousticProbeProvider { _, candidate ->
            assertEquals(initial, candidate)
            probes++
            probe(candidate, warning)
        }
        val result = AcousticMixVerifier.verifyWithRepair(req, initial, provider)
        val report = assertNotNull(result.acousticVerification)
        assertFalse(report.gates.getValue(gate))
        assertTrue(report.passed, report.toString())
        assertEquals(1, report.repairPasses)
        assertEquals(1, probes)
        assertEquals(initial, result.copy(acousticVerification = null))
    }

    @Test fun phraseWarningDoesNotMoveFrozenExit() {
        val req = request().let { it.copy(outTrack = it.outTrack.copy(lyricSpans = listOf(LyricPhraseSpan(123_000, 125_000)))) }
        assertAdvisory(AcousticGate.G1_PHRASE, req) { _, row -> row[4] = .2 }
    }

    @Test fun g1AcceptsLyricEndAndRejectsShortBreath() {
        val p = plan().copy(requiredStems = DeckTarget.entries.map { DeckStemRequirement(it, StemKind.VOCALS) }.toSet())
        val provider = AcousticProbeProvider { _, _ -> probe(p) { _, r -> r[4] = .2 } }
        val req = request()
        val blocked = req.copy(outTrack = req.outTrack.copy(lyricSpans = listOf(LyricPhraseSpan(123_000, 125_000))))
        assertFalse(AcousticMixVerifier.verify(blocked.copy(outTrack = blocked.outTrack.copy(
            breathPocketsMs = listOf(TimeRangeMs(123_990, 124_020)))), p, provider).gates.getValue(AcousticGate.G1_PHRASE))
        assertTrue(AcousticMixVerifier.verify(req.copy(outTrack = req.outTrack.copy(
            lyricSpans = listOf(LyricPhraseSpan(123_000, 124_000)))), p, provider).gates.getValue(AcousticGate.G1_PHRASE))
    }

    @Test fun isolatedVocalClashIsAdvisoryWithoutMovingSourceHold() {
        val p = plan().copy(requiredStems = DeckTarget.entries.map { DeckStemRequirement(it, StemKind.VOCALS) }.toSet())
        assertAdvisory(AcousticGate.G2_DUAL_VOCAL, initial = p) { time, row ->
            if (time < 1_000) { row[4] = .2; row[5] = .2 }
        }
    }

    @Test fun g3TradesBassOverQuarterBeatOnSwapDownbeat() {
        val p = plan()
        val result = p.copy(choreography = p.choreography!!.copy(bassEdges = listOf(LinkedBassEdge(2_000, DeckTarget.IN))))
        assertAdvisory(AcousticGate.G3_SUB_BASS, initial = result) { _, row -> row[8] = .16 }
        val move = result.choreography!!
        val a = ClubEngineCurves(result, move).rackLanes(DeckTarget.OUT).first { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        val b = ClubEngineCurves(result, move).rackLanes(DeckTarget.IN).first { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        for (i in a.timesSec.indices) assertEquals(1f, a.values[i] * a.values[i] + b.values[i] * b.values[i], .00001f)
        val halfWidth = result.barDurationMs / 32_000.0
        assertTrue(2.0 - halfWidth in a.timesSec && 2.0 + halfWidth in a.timesSec)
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
            val release = fixed.overlapDurationMs / 1000.0
            val bar = fixed.barDurationMs / 1000.0
            assertTrue(lane.timesSec.zip(lane.values).filter { it.first in 0.0..(release - bar) }
                .all { it.second == if (deck == DeckTarget.OUT) 1f else 0f })
            if (deck == DeckTarget.OUT) assertEquals(1f, lane.values.first())
            else assertEquals(1f, lane.values.last())
        }
    }

    @Test fun g4NativeHoleThatIgnoresGainKeepsTheFirstCalibrationAndItsSourceGeometry() {
        val initial = plan()
        var probes = 0
        val result = AcousticMixVerifier.verifyWithRepair(request(), initial, AcousticProbeProvider { _, candidate ->
            assertEquals(initial, candidate.copy(choreography = initial.choreography))
            probes++
            probe(candidate) { time, row -> if (time in 1_000..2_000) row[13] = -22.0 }
        })
        val report = assertNotNull(result.acousticVerification)
        val move = assertNotNull(result.choreography)
        // The second correction changes nothing that was measured, so it is not stacked on the first.
        assertEquals(3, probes)
        assertEquals(2, report.repairPasses)
        assertTrue(AcousticHardDefect.ENERGY_HOLE in report.hardDefects)
        assertFalse(report.passed, "Gain calibration is not fresh PCM evidence")
        assertTrue(move.energyGain.any { it.mixMs in 1_000..2_000 && it.gainDb > 0 })
        assertTrue(move.energyGain.all { it.gainDb <= 3.0 })
        assertEquals(initial, result.copy(choreography = initial.choreography, acousticVerification = null))
    }

    /** A hole where only [yield] of the makeup gain is heard, as when the limiter takes the rest. */
    private fun stubbornHole(yield: (pass: Int) -> Double): Pair<AcousticProbeProvider, () -> Int> {
        var probes = 0
        return AcousticProbeProvider { _, candidate ->
            probes++
            val gains = candidate.choreography!!.energyGain
            probe(candidate) { time, row ->
                val lift = gains.minByOrNull { kotlin.math.abs(it.mixMs - (time + 100)) }?.gainDb ?: 0.0
                if (time in 1_000..2_400) row[13] = -20.5 + lift * yield(probes)
            }
        } to { probes }
    }

    @Test fun whatTheFirstCalibrationLeavesIsCorrectedOnTopOfIt() {
        val (provider, probes) = stubbornHole { .6 }
        val result = AcousticMixVerifier.verifyWithRepair(request(), plan(), provider)
        val report = result.acousticVerification!!
        assertEquals(AcousticVerdict.REPAIRED, report.verdict)
        assertEquals(3, probes())
        assertEquals(2, report.repairPasses)
        assertTrue(result.choreography!!.energyGain.maxOf { it.gainDb } in 3.1..6.0)
        // The report is the measurement of exactly the gains that will play.
        assertEquals(AcousticMixVerifier.verify(request(), result, provider).metrics, report.metrics)
    }

    @Test fun aLaterCorrectionThatMakesItWorseIsDropped() {
        val (provider, _) = stubbornHole { if (it < 3) .6 else -1.0 }
        val (once, _) = stubbornHole { .6 }
        val result = AcousticMixVerifier.verifyWithRepair(request(), plan(), provider)
        assertEquals(AcousticVerdict.FAILED, result.acousticVerification!!.verdict)
        assertTrue(result.choreography!!.energyGain.all { it.gainDb <= 3.0 })
        assertEquals(AcousticMixVerifier.verify(request(), result, once).metrics, result.acousticVerification!!.metrics)
    }

    @Test fun failedCalibrationRestoresPassingGainsAndTheirOwnMeasurement() {
        val initial = plan()
        var probes = 0
        val provider = AcousticProbeProvider { _, candidate ->
            probes++
            probe(candidate) { time, row ->
                if (time in 1_000..2_000) row[13] = if (candidate == initial) -10.0 else -22.0
            }
        }
        val result = AcousticMixVerifier.verifyWithRepair(request(), initial, provider)
        assertEquals(2, probes)
        assertEquals(initial, result.copy(acousticVerification = null))
        val report = assertNotNull(result.acousticVerification)
        assertEquals(AcousticVerdict.PASSED, report.verdict)
        assertTrue(report.hardDefects.isEmpty())
        assertEquals(1, report.repairPasses)
        assertTrue(report.repairsApplied.single().contains("ENERGY_HOLE"))
        assertEquals(AcousticMixVerifier.verify(request(), initial, provider),
            report.copy(repairPasses = 0, repairsApplied = emptyList()))
    }

    @Test fun inaudibleResidueOverADigitalPauseIsNotAJumpButAudibleSoundIs() {
        fun spike(level: Double) = AcousticMixVerifier.verify(request(), plan(), AcousticProbeProvider { _, p ->
            probe(p) { time, row -> if (time in 1_000..2_000) row[13] = level }.let { source ->
                source.copy(windows = source.windows.map {
                    if (it.contextFlag >= 2.0 && it.startFrame in 1_000L..2_000L) it.copy(summedLufs = -120.0) else it
                })
            }
        })
        assertTrue(spike(-98.0).passed)
        assertTrue(AcousticHardDefect.ENERGY_JUMP in spike(-40.0).hardDefects)
    }

    private fun phraseBlend() = plan().copy(overlapDurationMs = 24_000, swapDownbeatMs = 132_000,
        choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true, bassSwap = true))

    /** Level of a song whose bass is all but [rest] of its power, through the blend's bass breath. */
    private fun bassLed(rest: Double) = AcousticProbeProvider { _, candidate ->
        val kept = candidate.choreography!!.bassBreathFloor.toDouble()
        probe(candidate) { time, row ->
            if (time in 10_000 until 12_000) row[13] = -14.0 + 10 * kotlin.math.log10(rest + kept * kept * (1 - rest))
        }
    }

    @Test fun aBreathThatEmptiesABassLedSongKeepsEnoughBassInsteadOfMasterGain() {
        val before = AcousticMixVerifier.verify(request(), phraseBlend(), bassLed(.1))
        assertFalse(before.passed)
        val result = AcousticMixVerifier.verifyWithRepair(request(), phraseBlend(), bassLed(.1))
        val move = assertNotNull(result.choreography)
        assertEquals(AcousticVerdict.REPAIRED, result.acousticVerification!!.verdict)
        assertEquals(.667f, move.bassBreathFloor, .01f)
        assertTrue(move.energyGain.all { it.gainDb == 0.0 })
        val low = ClubEngineCurves(result, move, false).rackLanes(DeckTarget.OUT).first { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        assertTrue(low.timesSec.zipWithNext().all { (a, b) -> a < b })
        fun at(time: Double) = low.values[low.timesSec.indexOfLast { it <= time }]
        assertEquals(1f, at(5.0))
        assertEquals(move.bassBreathFloor, at(11.0), .01f)
        assertEquals(0f, at(12.6), .01f)
    }

    @Test fun aBreathTheCheckAcceptsStaysAFullBreath() {
        val result = AcousticMixVerifier.verifyWithRepair(request(), phraseBlend(), bassLed(.5))
        assertEquals(0f, result.choreography!!.bassBreathFloor)
        assertEquals(AcousticVerdict.PASSED, result.acousticVerification!!.verdict)
    }

    /** A hole the 5 LU allowance accepts can still make B's arrival a step the gate rejects. */
    @Test fun aRejectedArrivalStepIsRepairedToWhatTheGateAccepts() {
        val provider = AcousticProbeProvider { _, candidate ->
            val gains = candidate.choreography!!.energyGain
            probe(candidate) { time, row ->
                val lift = gains.minByOrNull { kotlin.math.abs(it.mixMs - (time + 100)) }?.gainDb ?: 0.0
                if (time in 1_000..2_400) row[13] = -18.9 + lift
            }
        }
        val before = AcousticMixVerifier.verify(request(), plan(), provider)
        assertTrue(before.metrics.getValue("energyDipLu") < 5.0)
        assertEquals(setOf(AcousticHardDefect.ENERGY_JUMP), before.hardDefects)
        val result = AcousticMixVerifier.verifyWithRepair(request(), plan(), provider)
        assertEquals(AcousticVerdict.REPAIRED, result.acousticVerification!!.verdict)
        val gains = result.choreography!!.energyGain.map { it.gainDb }
        assertTrue(gains.all { it in 0.0..3.0 })
        assertEquals(1.9, gains.max(), .01)
    }

    @Test fun calibrationThatWorsensAFailingMixIsDiscarded() {
        val initial = plan()
        fun provider(after: Double) = AcousticProbeProvider { _, candidate ->
            probe(candidate) { time, row ->
                if (time in 1_000..2_400) row[13] = if (candidate == initial) -24.0 else after
            }
        }
        val kept = AcousticMixVerifier.verifyWithRepair(request(), initial, provider(-30.0))
        assertEquals(initial, kept.copy(acousticVerification = null))
        assertEquals(AcousticVerdict.FAILED, kept.acousticVerification!!.verdict)
        // Less wrong is still an improvement, so that calibration stays.
        val improved = AcousticMixVerifier.verifyWithRepair(request(), initial, provider(-22.0))
        assertNotEquals(initial.choreography, improved.choreography)
        assertEquals(AcousticVerdict.FAILED, improved.acousticVerification!!.verdict)
    }

    @Test fun g4NativeSpikeUsesLocalAttenuationWithoutReplacingTheMove() {
        val initial = plan()
        val result = AcousticMixVerifier.verifyWithRepair(request(), initial, AcousticProbeProvider { _, candidate ->
            probe(candidate) { time, row -> if (time in 1_000..2_000) row[13] = -10.0 }
        })
        val report = assertNotNull(result.acousticVerification)
        val move = assertNotNull(result.choreography)
        assertTrue(report.passed)
        assertEquals(1, report.repairPasses)
        assertEquals(initial.choreography?.technique, move.technique)
        assertTrue(move.energyGain.any { it.mixMs in 1_000..2_000 && it.gainDb < 0 })
        assertTrue(move.energyGain.filter { it.mixMs > 2_500 }.all { it.gainDb == 0.0 })
    }

    @Test fun gridPhaseWarningDoesNotNudgeIncomingDeck() {
        val req = request()
        val offset = req.copy(inTrack = req.inTrack.copy(beatsMs = req.inTrack.beatsMs.map { it + 20 }))
        assertAdvisory(AcousticGate.G5_KICK_LOCK, offset) { _, row -> row[11] = 0.0 }
    }

    @Test fun rawOnsetVarianceDoesNotPivotAnyMode() {
        for (level in DjLevel.entries) {
            val p = plan(level)
            val result = AcousticMixVerifier.verifyWithRepair(request(level), p, AcousticProbeProvider { _, candidate ->
                probe(candidate) { time, row -> row[11] = if (time % 200 == 0L) 30.0 else -30.0 }
            })
            val report = assertNotNull(result.acousticVerification)
            assertTrue(report.gates.getValue(AcousticGate.G5_KICK_LOCK))
            assertEquals(p.choreography, result.choreography)
        }
    }

    @Test fun g6CarvesMelodyAbove650HzBeforeOverlap() {
        val p = plan()
        val result = p.copy(choreography = p.choreography!!.copy(melodySwap = true))
        assertAdvisory(AcousticGate.G6_HARMONY, initial = result) { _, row -> row[12] = .8 }
        val high = ClubEngineCurves(result, result.choreography!!).rackLanes(DeckTarget.OUT)
            .first { it.kind == Vc109LaneKind.LR4_HIGH_MID_GAIN }
        assertEquals(0f, high.values[high.timesSec.indexOf(result.barDurationMs / 4_000.0)])
    }

    @Test fun gridWarningKeepsFestivalMoveAndCannotReviveBannedFallbacks() {
        val req = request(DjLevel.FESTIVAL)
        val p = plan(DjLevel.FESTIVAL)
        val offset = req.copy(inTrack = req.inTrack.copy(beatsMs = req.inTrack.beatsMs.map { it + 35 }))
        assertAdvisory(AcousticGate.G5_KICK_LOCK, offset, p)
        assertNull(ForbiddenFxGuard.modeRefusal(DjLevel.FESTIVAL, p.recipeId, p.choreography?.technique))
    }

    @Test fun harmonyWarningDoesNotRerenderOrDegradeFestival() {
        val seen = mutableSetOf<DjTechnique>()
        val initial = plan(DjLevel.FESTIVAL)
        val fixed = AcousticMixVerifier.verifyWithRepair(request(DjLevel.FESTIVAL), initial, AcousticProbeProvider { _, p ->
            seen += p.choreography!!.technique
            probe(p) { _, row -> row[12] = .9 }
        })
        val report = assertNotNull(fixed.acousticVerification)
        assertFalse(report.gates.getValue(AcousticGate.G6_HARMONY))
        assertTrue(report.passed)
        assertEquals(1, report.repairPasses)
        assertEquals(setOf(initial.choreography!!.technique), seen)
        assertEquals(initial.choreography.technique, fixed.choreography?.technique)
    }
}
