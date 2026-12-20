package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MixClockAcousticTruthTest {
    private fun track(
        id: String,
        bpm: Double = 120.0,
        bassAtBeat: (Int) -> Float = { -18f },
        vocals: List<Float> = List(9_000) { 0f },
    ): TrackAnalysisV3 {
        val beatMs = 60_000.0 / bpm
        val barMs = (4 * beatMs).roundToLong()
        val beats = List((180_000.0 / beatMs).toInt()) { (it * beatMs).roundToLong() }
        return TrackAnalysisV3(
            trackId = id,
            durationMs = 180_000L,
            analysisLevel = AnalysisLevel.FULL,
            bpm = bpm,
            gridConfidence = .95f,
            beatsMs = beats,
            downbeatsMs = beats.filterIndexed { i, _ -> i % 4 == 0 },
            structure = SongStructureV3(
                phrases = beats.mapIndexedNotNull { i, ms ->
                    PhraseBoundaryV3(ms, i / 4, confidence = .95f).takeIf { i % 16 == 0 }
                },
                sections = listOf(
                    StructureSectionV3(0L, 4 * barMs, type = SectionType.INTRO, energy = .6f),
                    StructureSectionV3(4 * barMs, 144_000L, type = SectionType.CHORUS, energy = .85f),
                    StructureSectionV3(144_000L, 180_000L, type = SectionType.OUTRO, energy = .65f),
                ),
            ),
            energyCurve = List(180) { .8f },
            perBeatSubBassRmsDb = List(beats.size, bassAtBeat),
            vocalPresence50fps = vocals,
            keyCamelot = "8A",
            keyConfidence = .95f,
        )
    }

    @Test
    fun compiledLaneProbeReflectsRealLowSwapAndDetectsHighMidHole() {
        val a = track("a")
        val b = track("b")
        val req = PlannerRequest(1, a, b, djLevel = DjLevel.CLUB, positionMs = 0)
        // Even with move.bassSwap == false, PHRASE_BLEND compiles a single-owner LR4_LOW_GAIN swap.
        val blend = TransitionPlanV1(
            planId = "p-blend", generation = 1, outTrackId = "a", inTrackId = "b",
            djLevel = DjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = 128_000, frozenEntryMs = 0, swapDownbeatMs = 136_000,
            overlapDurationMs = 16_000, barDurationMs = 2_000, recipeId = "S2", recipeName = "Phrase",
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 0.0),
            choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true, bassSwap = false),
        )
        val probe = EnvelopeAcousticProbeProvider.probe(req, blend)
        val beforeSwap = probe.windows.first { it.startFrame == 4_000L }
        val afterSwap = probe.windows.first { it.startFrame == 12_000L }
        assertTrue(beforeSwap.incomingSubBassRms < 1e-4, "expected B sub-bass carved pre-strike, got ${beforeSwap.incomingSubBassRms}")
        assertTrue(afterSwap.outgoingSubBassRms < 1e-4, "expected A sub-bass carved post-strike, got ${afterSwap.outgoingSubBassRms}")

        // Brief structural rise with melodySwap=true hands the melody over at the strike: A keeps its high-mid band until B is there.
        val briefHole = TransitionPlanV1(
            planId = "p-hole", generation = 1, outTrackId = "a", inTrackId = "b",
            djLevel = DjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = 128_000, frozenEntryMs = 0, swapDownbeatMs = 138_000,
            overlapDurationMs = 12_000, barDurationMs = 2_000, recipeId = "S5", recipeName = "Structural",
            recipeParams = mapOf(
                "clubEngine" to 1.0, "incomingHoldSec" to 0.5,
                "structuralPhraseExchange" to 1.0, "structuralBriefRise" to 1.0,
            ),
            choreography = Vc108Choreography(DjTechnique.CLEAN_PHRASE_HANDOVER, melodySwap = true),
        )
        val report = AcousticMixVerifier.verify(req, briefHole, EnvelopeAcousticProbeProvider)
        val holeSec = report.metrics["highMidHoleSec"] ?: 0.0
        assertTrue(holeSec < 1.0, "the melody band must not sit empty for bars before the strike, got $holeSec")
    }

    @Test
    fun windowedP75SubBassCarvesAcrossSingleBeatKickRest() {
        // Drop sub-bass to silence on every downbeat (every 4th beat) while keeping beats 1..3 strong (-18 dB).
        val syncopatedBass: (Int) -> Float = { i -> if (i % 4 == 0) -90f else -18f }
        val a = track("a", bassAtBeat = syncopatedBass)
        val b = track("b", bassAtBeat = syncopatedBass)
        val req = PlannerRequest(1, a, b, djLevel = DjLevel.CLUB, positionMs = 60_000, preferNoStemVariant = true)
        val candidates = ClubEnginePlanner.generateCandidates(req, BuiltInRecipeCatalog.entries).candidates
        val velvet = assertNotNull(candidates.firstOrNull { it.choreography?.technique == DjTechnique.VELVET_BLEND })
        assertTrue(velvet.choreography?.bassSwap == true, "windowed P75 should still detect bass over single-beat kick rests")
        assertTrue(velvet.choreography?.bassEdges.orEmpty().isNotEmpty())
        val bassTrade = candidates.firstOrNull { it.choreography?.technique == DjTechnique.BASS_TRADE }
        assertNotNull(bassTrade, "BASS_TRADE should remain admissible when kick rests on the swap beat")
    }

    @Test
    fun mixClockVocalScoringRewardsSequentialCallResponseAndNeverMapsUnknownToNeutral() {
        // Sequential call/response: A sings 128..135s, B sings 9..16s (in 16s overlap: A ends before B starts).
        val aVoc = List(9_000) { i -> val ms = i * 20L; if (ms in 128_000L..135_000L) .85f else 0f }
        val bVocSeq = List(9_000) { i -> val ms = i * 20L; if (ms in 9_000L..16_000L) .85f else 0f }
        // Simultaneous clash: B sings 0..10s right over A's 128..135s vocal.
        val bVocClash = List(9_000) { i -> val ms = i * 20L; if (ms in 0L..10_000L) .85f else 0f }

        val plan = TransitionPlanV1(
            planId = "p-voc", generation = 1, outTrackId = "a", inTrackId = "b",
            djLevel = DjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = 128_000, frozenEntryMs = 0, swapDownbeatMs = 136_000,
            overlapDurationMs = 16_000, barDurationMs = 2_000, recipeId = "S2", recipeName = "Phrase",
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 0.0),
            choreography = Vc108Choreography(DjTechnique.PHRASE_BLEND, beatMatched = true, bassSwap = true),
        )
        val seqReq = PlannerRequest(1, track("a", vocals = aVoc), track("b", vocals = bVocSeq), djLevel = DjLevel.CLUB, positionMs = 0)
        val clashReq = PlannerRequest(1, track("a", vocals = aVoc), track("b", vocals = bVocClash), djLevel = DjLevel.CLUB, positionMs = 0)
        val unknownReq = PlannerRequest(
            1, track("a", vocals = emptyList()), track("b", vocals = emptyList()), djLevel = DjLevel.CLUB, positionMs = 0,
        )

        val seqScore = assertNotNull(MaestroJointRanker.rank(seqReq, listOf(plan), 1).firstOrNull())
        val clashScore = assertNotNull(MaestroJointRanker.rank(clashReq, listOf(plan), 1).firstOrNull())
        val unknownScore = assertNotNull(MaestroJointRanker.rank(unknownReq, listOf(plan), 1).firstOrNull())

        assertEquals(0.0, seqScore.scoreParts["dualVocalClashSec"] ?: -1.0, 1e-6)
        assertEquals(0.0, seqScore.scoreParts["mixDualVocalClashCost"] ?: -1.0, 1e-6)
        assertTrue((clashScore.scoreParts["dualVocalClashSec"] ?: 0.0) >= 4.0, "got ${clashScore.scoreParts}")
        assertTrue(
            (seqScore.scoreParts["musical"] ?: 0.0) > (clashScore.scoreParts["musical"] ?: 1.0) + 0.25,
            "sequential call/response should strongly outscore dual vocal clash: seq=${seqScore.scoreParts} clash=${clashScore.scoreParts}",
        )
        assertEquals(1.0, unknownScore.scoreParts["vocalUnknown"])
        assertTrue(
            (unknownScore.scoreParts["vocal"] ?: 1.0) <= 0.55,
            "UNKNOWN vocal evidence must not map to .25 neutral (~0.82); got ${unknownScore.scoreParts["vocal"]}",
        )
    }

    @Test
    fun honestExposureTelemetryReplacesMisleadingOpeningPreservedOnBriefRise() {
        // Wide tempo gap (>18%) with active bass/vocals during the lead-in and a clean vocal phrase finish
        // at the 144s chorus->outro boundary -> triggers structuralBriefRise without blocking exit.
        val outVoc = List(9_000) { i -> val ms = i * 20L; if (ms < 143_500L) .8f else 0f }
        val inVoc = List(9_000) { .8f }
        val a = track("wide-a", bpm = 112.0, vocals = outVoc)
        val b = track("wide-b", bpm = 90.0, vocals = inVoc)
        val req = PlannerRequest(1, a, b, djLevel = DjLevel.CLUB, positionMs = 0, preferNoStemVariant = true)
        val candidates = ClubEnginePlanner.generateCandidates(req, BuiltInRecipeCatalog.entries).candidates
        val structural = assertNotNull(
            candidates.firstOrNull { it.recipeParams["structuralBriefRise"] == 1.0 },
            "expected a structuralBriefRise candidate",
        )
        val silentAdvance = structural.recipeParams["silentAdvanceMs"] ?: 0.0
        val firstAudibleSrc = structural.recipeParams["firstAudibleInSourceMs"] ?: 0.0
        assertTrue(silentAdvance > 2_000.0, "expected substantial silentAdvanceMs, got $silentAdvance")
        assertTrue(firstAudibleSrc > structural.frozenEntryMs + 2_000.0)
        assertFalse("Incoming opening preserved" in structural.placementReasons)
        assertTrue(structural.placementReasons.any { it.startsWith("Late fader rise at ") }, "${structural.placementReasons}")
    }

    @Test
    fun codaEnergyContinuityDoesNotReachBackIntoPreOutroChorus() {
        // Outgoing chorus is loud (0.95) until 144s, then decays softly (0.20) across its outro coda;
        // incoming track opens softly (0.20). Strike at 146s (1 bar into coda) must not reach back into 142s chorus.
        val outEnergy = List(180) { sec -> if (sec < 144) .95f else .20f }
        val inEnergy = List(180) { sec -> if (sec < 20) .20f else .85f }
        val a = track("coda-a").copy(energyCurve = outEnergy)
        val b = track("coda-b").copy(energyCurve = inEnergy)
        val req = PlannerRequest(1, a, b, djLevel = DjLevel.CLUB, positionMs = 0)
        val codaPlan = TransitionPlanV1(
            planId = "p-coda", generation = 1, outTrackId = "coda-a", inTrackId = "coda-b",
            djLevel = DjLevel.CLUB, geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = 144_000, frozenEntryMs = 0, swapDownbeatMs = 146_000,
            overlapDurationMs = 8_000, barDurationMs = 2_000, recipeId = "S5", recipeName = "Coda",
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 0.0),
            choreography = Vc108Choreography(DjTechnique.CLEAN_PHRASE_HANDOVER, outgoingCodaEndMs = 8_000L),
        )
        val ranked = assertNotNull(MaestroJointRanker.rank(req, listOf(codaPlan), 1).firstOrNull())
        val energyScore = ranked.scoreParts["energy"] ?: 0.0
        assertTrue(energyScore >= 0.90, "fading coda matching soft intro should score >= 0.90 energy, got $energyScore")
    }
}
