package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A plan is committed only if it can play. These pin that contract (what ranks, what is kept as evidence,
 * what an empty probe is) without pinning which move a given pair prefers.
 */
class ExecutableRankingTest {
    private val nothingReady = StemReadiness { !it.needsStems }
    private val everythingReady = StemReadiness { true }

    @Test fun aStemMoveWithoutItsStemsIsNotRankedAndTheStemlessMoveBeatsNothing() {
        val (bed, stemless) = candidates()
        val ranked = MaestroJointRanker.rank(vocalRequest(nothingReady), listOf(bed, stemless), 3)
        assertTrue(ranked.isNotEmpty())
        assertTrue(ranked.none { it.needsStems }, "a stem move must not be chosen without its stems")
        assertTrue(ranked.none { it.isFloor })
        assertEquals(stemless.choreography?.technique, ranked.first().choreography?.technique)
        assertNotEqualsId(bed, ranked.first())
    }

    @Test fun aStemMoveWithItsStemsInHandIsKept() {
        val (bed, _) = candidates()
        val ranked = MaestroJointRanker.rank(vocalRequest(everythingReady), listOf(bed), 3)
        assertEquals(DjTechnique.INSTRUMENTAL_BED, ranked.single().choreography?.technique)
        assertEquals(true, assertNotNull(MaestroJointRanker.rankWithEvidence(vocalRequest(everythingReady), listOf(bed), 3))
            .evidence.executable.single().stemsReady)
    }

    @Test fun theChosenPlanCarriesItsEvidenceThroughThePortfolio() {
        val portfolio = PairPlanner.planPortfolio(vocalRequest(nothingReady))
        val winner = assertNotNull(portfolio.winner)
        val evidence = assertNotNull(winner.candidateEvidence)
        assertTrue(winner.topScores.isNotEmpty() && winner.topScores == evidence.executable, "topScores is the executable top 3")
        assertTrue(evidence.executable.none { it.needsStems })
        assertFalse(winner.needsStems)
    }

    @Test fun readinessIsAskedPerCandidateOnTheCandidatesOwnPlan() {
        val (bed, stemless) = candidates()
        val asked = mutableListOf<TransitionPlanV1>()
        val request = vocalRequest(StemReadiness { plan -> asked += plan; false })
        MaestroJointRanker.rank(request, listOf(bed, stemless), 3)
        assertTrue(asked.isNotEmpty() && asked.all { it.needsStems }, "only stem moves are asked, and by plan: $asked")
        assertTrue(asked.any { it.frozenExitMs == bed.frozenExitMs && it.frozenEntryMs == bed.frozenEntryMs })
    }

    @Test fun evidenceKeepsBothPoolsWithScorePartsAndTheBestStemlessAlternative() {
        val (bed, stemless) = candidates()
        val ranking = assertNotNull(MaestroJointRanker.rankWithEvidence(vocalRequest(nothingReady), listOf(bed, stemless), 3))
        val evidence = ranking.evidence
        assertEquals("exact", evidence.stemReadiness)
        assertTrue(evidence.assumed.any { it.needsStems }, "the assumed pool still shows the stem move that could not play")
        assertTrue(evidence.executable.none { it.needsStems })
        assertTrue(evidence.assumed.first { it.needsStems }.stemsReady == false)
        assertEquals(bed.requiredStems.map { it.deck }.toSet(), evidence.assumed.first { it.needsStems }.requiredStemDecks)
        assertNotNull(evidence.bestStemless)
        assertTrue(evidence.assumed.all { it.parts.isNotEmpty() && it.parts.values.all(Double::isFinite) })
        assertTrue(evidence.executable.size <= 3)
    }

    @Test fun withoutAReadinessCheckStemsAreTakenOnFaithAndSaidSo() {
        val (bed, stemless) = candidates()
        val evidence = assertNotNull(MaestroJointRanker.rankWithEvidence(vocalRequest(null), listOf(bed, stemless), 3)).evidence
        assertEquals("assumed", evidence.stemReadiness)
        assertNull(evidence.assumed.first { it.needsStems }.stemsReady)
    }

    @Test fun anEmptyNativeProbeKeepsThePlannersEnvelopeReportAndNamesTheBranch() {
        val (_, stemless) = candidates()
        val envelope = AcousticVerificationReport(
            gates = AcousticGate.entries.associateWith { true }, metrics = mapOf("energyDipLu" to 1.0),
            source = AcousticProbeSource.ENVELOPE_SIMULATION, verdict = AcousticVerdict.PASSED, qualityScore = .8,
        )
        val held = stemless.copy(acousticVerification = envelope)
        val request = vocalRequest(null)

        val nullProbe = AcousticMixVerifier.verifyWithRepair(request, held) { _, _ -> null }
        val kept = assertNotNull(nullProbe.acousticVerification)
        assertEquals(AcousticProbeSource.ENVELOPE_SIMULATION, kept.source)
        assertEquals(AcousticVerdict.PASSED, kept.verdict, "the planner's own evidence is not overwritten by NO_PROBE")
        assertEquals("no_probe:provider_returned_null", kept.probeNote)

        val noWindows = AcousticMixVerifier.verifyWithRepair(request, held) { _, _ ->
            AcousticProbe(1_000, emptyList(), AcousticProbeSource.NATIVE_PCM)
        }
        assertEquals("no_probe:empty_window_set", noWindows.acousticVerification?.probeNote)
        assertEquals(AcousticProbeSource.ENVELOPE_SIMULATION, noWindows.acousticVerification?.source)
    }

    @Test fun noProbeWithNothingHeldIsNeverAPass() {
        val (_, stemless) = candidates()
        val report = assertNotNull(AcousticMixVerifier.verifyWithRepair(vocalRequest(null), stemless.copy(acousticVerification = null)) { _, _ -> null }
            .acousticVerification)
        assertEquals(AcousticVerdict.NO_PROBE, report.verdict)
        assertFalse(report.passed)
        assertEquals("no_probe:provider_returned_null", report.probeNote)
    }

    @Test fun dryPortfolioDoesNotDependOnAnUnrelatedCacheHitAndRetainsTheCounterfactual() {
        val wet = vocalRequest(nothingReady)
        val cold = wet.copy(stemsExpected = false, preferNoStemVariant = true)
        val a = assertNotNull(PairPlanner.planPortfolio(cold).winner)
        val b = assertNotNull(PairPlanner.planPortfolio(wet).winner)
        assertEquals(a.copy(candidateEvidence = null), b.copy(candidateEvidence = null))
        val evidence = assertNotNull(a.candidateEvidence)
        assertEquals("exact", evidence.stemReadiness)
        assertTrue(evidence.assumed.any { it.needsStems && it.stemsReady == false })
        assertEquals(a.choreography?.technique?.name, evidence.executable.first().technique)
    }

    /** M6, cold29: stems were separated for a ride that lost to a dry blend the hint had never been compared with. */
    @Test fun theMoveStemsAreWantedForIsTheOneThatPlaysOnceTheyAreReady() {
        for (energy in listOf(25, 50, 66, 100)) {
            val hint = assertNotNull(PairPlanner.planPortfolio(vocalRequest(nothingReady).copy(mixEnergy = energy)).winner)
            val played = assertNotNull(PairPlanner.planPortfolio(vocalRequest(everythingReady).copy(mixEnergy = energy)).winner)
            val wanted = assertNotNull(hint.candidateEvidence).assumed.first()
            assertEquals(listOf<Any>(played.recipeId, played.frozenExitMs, played.frozenEntryMs, played.overlapDurationMs),
                listOf<Any>(wanted.recipeId, wanted.exitMs, wanted.entryMs, wanted.overlapMs), "energy $energy")
        }
    }

    @Test fun exactExclusionDoesNotKillOtherPlacementsOrTheDryArrangement() {
        val (bed, dry) = candidates()
        val alternative = bed.copy(planId = "other-placement", overlapDurationMs = bed.overlapDurationMs + 1000)
        val ranked = MaestroJointRanker.rank(vocalRequest(everythingReady).copy(excludedPlanIds = setOf(bed.planId)),
            listOf(bed, alternative, dry), 3)
        assertTrue(ranked.any { it.planId == alternative.planId })
        assertTrue(ranked.any { it.planId == dry.planId })
        assertTrue(ranked.none { it.planId == bed.planId })
    }

    @Test fun aNullInitialProbeCannotInheritAnOldNativePass() {
        val (_, dry) = candidates()
        val native = AcousticVerificationReport(AcousticGate.entries.associateWith { true }, mapOf("truePeakDbtp" to -1.1),
            source = AcousticProbeSource.NATIVE_PCM, verdict = AcousticVerdict.PASSED)
        val outcome = AcousticMixVerifier.verifyWithRepair(vocalRequest(null), dry.copy(acousticVerification = native)) { _, _ -> null }
        val report = assertNotNull(outcome.acousticVerification)
        assertFalse(report.passed)
        assertEquals(AcousticVerdict.NO_PROBE, report.verdict)
        assertEquals("no_probe:provider_returned_null", report.probeNote)
    }

    // ---- fixtures -------------------------------------------------------------------------------------

    /** The instrumental-bed candidate (needs A's vocal split) and a plan that needs no stems at all. */
    private fun candidates(): Pair<TransitionPlanV1, TransitionPlanV1> {
        val generated = ClubEnginePlanner.generateCandidates(vocalRequest(null), BuiltInRecipeCatalog.entries).candidates
        val bed = assertNotNull(generated.firstOrNull { it.choreography?.technique == DjTechnique.INSTRUMENTAL_BED })
        val stemless = assertNotNull(generated.firstOrNull { it.choreography?.technique == DjTechnique.BASS_TRADE })
        assertTrue(bed.needsStems && !stemless.needsStems)
        return bed to stemless
    }

    private fun assertNotEqualsId(a: TransitionPlanV1, b: TransitionPlanV1) = assertTrue(a.planId != b.planId, "fresh plan id")

    private fun vocalRequest(readiness: StemReadiness?): PlannerRequest {
        val base = PlannerRequest(
            1, track("out", 120.0, 112_000), track("in", 120.0, (32 * 60_000 / 120.0).roundToLong()),
            djLevel = DjLevel.FESTIVAL, positionMs = 60_000, preferNoStemVariant = false,
        )
        return base.copy(
            stemsExpected = true, stemReadiness = readiness,
            outTrack = base.outTrack.copy(vocalPresence50fps = List(6_400) { .8f }),
            inTrack = base.inTrack.copy(vocalPresence50fps = List(6_400) { 0f }),
            lyricsOut = listOf(LyricSpanMs(96_000, 126_000)),
            lyricsIn = listOf(LyricSpanMs(4_000, 16_000)),
        )
    }

    private fun track(id: String, bpm: Double, arrival: Long): TrackAnalysisV3 {
        val beats = List((128_000 * bpm / 60_000).toInt()) { (it * 60_000.0 / bpm).roundToLong() }
        return TrackAnalysisV3(trackId = id, durationMs = 128_000, analysisLevel = AnalysisLevel.FULL,
            bpm = bpm, gridConfidence = .95f, beatsMs = beats, downbeatsMs = beats.filterIndexed { i, _ -> i % 4 == 0 },
            keyCamelot = "8A", keyConfidence = .95f, perBeatSubBassRmsDb = List(beats.size) { -18f },
            energyCurve = List(128) { .7f }, vocalPresence50fps = List(6_400) { 0f },
            structure = SongStructureV3(phrases = beats.mapIndexedNotNull { i, ms ->
                PhraseBoundaryV3(ms, i / 4, confidence = .95f).takeIf { i % 32 == 0 }
            }, drops = listOf(DropEventV3(arrival))))
    }
}
