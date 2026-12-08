package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlin.test.*

/** Reachability and physical safety, not recipe-choice expectations. */
class SoftAdmissionRegressionTest {
    private fun track(id: String) = TrackAnalysisV3(
        trackId = id, durationMs = 180_000, analysisLevel = AnalysisLevel.FULL,
        bpm = 120.0, gridConfidence = .95f,
        beatsMs = (0L..180_000L step 500).toList(), downbeatsMs = (0L..180_000L step 2_000).toList(),
        energyCurve = List(180) { .6f }, vocalPresence50fps = List(9_000) { .92f },
        structure = SongStructureV3(labelConfidence = .25f,
            phrases = (0L..180_000L step 8_000).map { PhraseBoundaryV3(it, (it / 2_000).toInt()) },
            sections = listOf(
                StructureSectionV3(0, 8_000, type = SectionType.VERSE, energy = .6f, confidence = .25f),
                StructureSectionV3(8_000, 16_000, type = SectionType.CHORUS, energy = .6f, confidence = .25f),
                StructureSectionV3(16_000, 180_000, type = SectionType.VERSE, energy = .6f, confidence = .25f),
            )),
    )

    @Test fun highVocalPostVersePairRetainsCandidatesAtEveryEnergy() {
        // Decoded B begins after the coarse first verse/peak labels. The old
        // structural wall rejected every cue, including the legal decoded floor.
        val incoming = track("in")
        for (energy in listOf(0, 50, 100)) {
            val request = PlannerRequest(1, track("out"), incoming, djLevel = DjLevel.CLUB,
                positionMs = 30_000, preferNoStemVariant = true, mixEnergy = energy,
                inDecodeRangeMs = TimeRangeMs(24_000, 180_000))
            val stats = ClubEnginePlanner.SearchStats()
            val generated = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries, searchStats = stats)
            assertTrue(generated.candidates.isNotEmpty(), "energy=$energy: ${generated.refusalDetail}")
            assertTrue(generated.candidates.all { it.frozenEntryMs >= 24_000 })
            assertTrue(MaestroJointRanker.rank(request, generated.candidates, 4).isNotEmpty(), "secondary veto energy=$energy")
            assertTrue(stats.evaluatedPlacements in 1..720, "checks=${stats.evaluatedPlacements}")
        }
        assertTrue(TrackSignalOps.entryAllowed(incoming, 24_000, false))
        assertTrue(TrackSignalOps.entryPreferencePenalty(incoming, 24_000, false) >
            TrackSignalOps.entryPreferencePenalty(incoming, 0, false))
    }

    @Test fun activeVocalCueRemainsAdmittedButBreathAndLyricOnsetCostLess() {
        val incoming = track("in")
        val breath = incoming.copy(breathPocketsMs = listOf(TimeRangeMs(24_000, 24_200)))
        val lyric = incoming.copy(lyricSpans = listOf(LyricPhraseSpan(24_000, 26_000)))
        assertTrue(TrackSignalOps.entryAllowed(incoming, 24_000, false))
        assertTrue(TrackSignalOps.vocalEntryPenalty(incoming, 24_000) > TrackSignalOps.vocalEntryPenalty(breath, 24_000))
        assertTrue(TrackSignalOps.vocalEntryPenalty(incoming, 24_000) > TrackSignalOps.vocalEntryPenalty(lyric, 24_000))
        assertFalse(TrackSignalOps.entryAllowed(incoming, -1, false))
        assertFalse(TrackSignalOps.entryAllowed(incoming, incoming.durationMs + 1, false))
    }

    private fun plan(report: AcousticVerificationReport) = TransitionPlanV1(
        planId = "soft", generation = 1, outTrackId = "out", inTrackId = "in", djLevel = DjLevel.CLUB,
        geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 120_000, frozenEntryMs = 0,
        swapDownbeatMs = 122_000, overlapDurationMs = 4_000, barDurationMs = 2_000,
        recipeId = "S2", recipeName = "admission fixture", acousticVerification = report,
        choreography = Vc108Choreography(DjTechnique.LR4_BASS_SWAP, beatMatched = true),
    )

    @Test fun simulatedEnergyAndUncarvedHarmonyCostRankingButDoNotVeto() {
        val report = AcousticVerificationReport(
            gates = mapOf(AcousticGate.G4_ENERGY to false, AcousticGate.G6_HARMONY to false),
            metrics = emptyMap(), source = AcousticProbeSource.ENVELOPE_SIMULATION,
            verdict = AcousticVerdict.FAILED, hardDefects = setOf(AcousticHardDefect.ENERGY_HOLE), qualityScore = .2,
        )
        val request = PlannerRequest(1, track("out"), track("in"), djLevel = DjLevel.CLUB, positionMs = 0)
        val scored = MaestroJointRanker.scored(request, listOf(plan(report)))
        assertEquals(1, scored.size)
        assertTrue(scored.single().second.parts.getValue("simulatedEnergyCost") < 0)
        assertTrue(scored.single().second.parts.getValue("harmonyCost") < 0)
        val clean = report.copy(gates = report.gates.mapValues { true }, verdict = AcousticVerdict.PASSED,
            hardDefects = emptySet())
        assertTrue(MaestroJointRanker.scored(request, listOf(plan(clean))).single().second.total > scored.single().second.total)
        for (defect in listOf(AcousticHardDefect.NON_FINITE_PCM, AcousticHardDefect.CLIPPING)) {
            assertTrue(MaestroJointRanker.rank(request, listOf(plan(report.copy(hardDefects = setOf(defect)))), 1).isEmpty())
        }
    }
}
