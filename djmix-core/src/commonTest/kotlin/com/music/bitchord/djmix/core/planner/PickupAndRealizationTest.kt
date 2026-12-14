package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.LinkedBassEdge
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlinx.serialization.json.Json
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PickupAndRealizationTest {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private fun meteredTrack(
        id: String,
        bpm: Double,
        measuredBeatsPerBar: Int,
        durationMs: Long = 220_000L,
        openingMs: Long = 0L,
        introBars: Int = 8,
        downbeatLimit: Int? = null,
        bassDb: (Long) -> Float = { -16f },
        vocalLevel: Float = 0.02f,
        metadataBeatsPerBar: Int = 4,
    ): TrackAnalysisV3 {
        val beatMs = 60_000.0 / bpm
        val barMs = measuredBeatsPerBar * beatMs
        val beats = (0..(durationMs / beatMs).toInt()).map { (it * beatMs).roundToLong() }.filter { it < durationMs }
        val allDownbeats = beats.filterIndexed { i, _ -> i % measuredBeatsPerBar == 0 }
        val downbeats = downbeatLimit?.let { allDownbeats.take(it) } ?: allDownbeats
        val introEnd = (introBars * barMs).roundToLong().coerceAtMost(durationMs / 2)
        val outroStart = (durationMs - 16 * barMs).roundToLong().coerceAtLeast(introEnd + 1)
        val phrases = (0..(durationMs / (8 * barMs)).toInt()).map { (it * 8 * barMs).roundToLong() }.filter { it < durationMs }
        return TrackAnalysisV3(
            trackId = id,
            durationMs = durationMs,
            analysisLevel = AnalysisLevel.FULL,
            bpm = bpm,
            beatsPerBar = metadataBeatsPerBar,
            gridConfidence = 0.95f,
            audibleEndMs = durationMs,
            silentIntroEndMs = openingMs,
            beatsMs = beats,
            downbeatsMs = downbeats,
            keyCamelot = "8A",
            keyConfidence = 0.9f,
            energyCurve = List((durationMs / 1_000L).toInt().coerceAtLeast(1)) { 0.7f },
            perBeatSubBassRmsDb = beats.map(bassDb),
            vocalPresence50fps = List((durationMs / 20L).toInt().coerceAtLeast(1)) { vocalLevel },
            structure = SongStructureV3(
                phraseLenBars = 8,
                phrases = phrases.mapIndexed { i, at -> PhraseBoundaryV3(at, i * 8, 0.9f) },
                sections = listOf(
                    StructureSectionV3(0L, introEnd, type = SectionType.INTRO, energy = 0.6f),
                    StructureSectionV3(introEnd, outroStart, type = SectionType.VERSE, energy = 0.85f),
                    StructureSectionV3(outroStart, durationMs, type = SectionType.OUTRO, energy = 0.65f),
                ),
            ),
        )
    }

    @Test
    fun realizationFingerprintDistinguishesRealizationsSharingSignatureMoveAndCollapsesDuplicateIds() {
        val out = meteredTrack("a", 112.0, 4)
        val incoming = meteredTrack("b", 90.0, 4)
        val req = PlannerRequest(1L, out, incoming, djLevel = DjLevel.CLUB, positionMs = 0L, preferNoStemVariant = true)
        val passReport = AcousticVerificationReport(
            gates = AcousticGate.entries.associateWith { it != AcousticGate.G5_KICK_LOCK },
            metrics = emptyMap(),
            source = AcousticProbeSource.ENVELOPE_SIMULATION,
            unavailableEvidence = setOf(AcousticGate.G2_DUAL_VOCAL),
            verdict = AcousticVerdict.PASSED,
            qualityScore = 0.82,
        )
        val pickup = TransitionPlanV1(
            planId = "plan-1-S5-pickup",
            generation = 1L,
            outTrackId = "a",
            inTrackId = "b",
            djLevel = DjLevel.CLUB,
            geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = 160_000L,
            frozenEntryMs = 0L,
            swapDownbeatMs = 164_000L,
            overlapDurationMs = 6_000L,
            barDurationMs = 2_000L,
            recipeId = "S5",
            recipeName = "Clean Phrase Handover",
            recipeParams = mapOf("clubEngine" to 1.0, "structuralPhraseExchange" to 1.0, "pickupToBuild" to 1.0),
            choreography = Vc108Choreography(DjTechnique.CLEAN_PHRASE_HANDOVER),
            acousticVerification = passReport,
        )
        val briefRise = pickup.copy(
            planId = "plan-1-S5-brief",
            frozenExitMs = 152_000L,
            overlapDurationMs = 14_000L,
            recipeParams = mapOf("clubEngine" to 1.0, "structuralPhraseExchange" to 1.0, "structuralBriefRise" to 1.0),
        )
        val duplicateWithDifferentId = pickup.copy(planId = "plan-99-S5-pickup-dup", generation = 99L)

        assertNotEquals(pickup.realizationFingerprint(), briefRise.realizationFingerprint())
        assertEquals(pickup.realizationFingerprint(), duplicateWithDifferentId.realizationFingerprint())

        val ranked = MaestroJointRanker.rank(req, listOf(pickup, duplicateWithDifferentId, briefRise), limit = 5)
        assertEquals(2, ranked.size, "distinct realizations sharing signatureMove must survive; duplicate id must collapse")
        assertEquals(setOf(pickup.planId, briefRise.planId), ranked.map { it.planId }.toSet())

        // Wire compatibility: omitted when null, preserved when explicitly set.
        assertNull(pickup.realizationFingerprint)
        assertFalse(json.encodeToString(TransitionPlanV1.serializer(), pickup).contains("realizationFingerprint"))
        val stamped = pickup.copy(realizationFingerprint = pickup.realizationFingerprint())
        val encoded = json.encodeToString(TransitionPlanV1.serializer(), stamped)
        assertTrue(encoded.contains("realizationFingerprint"))
        assertEquals(stamped, json.decodeFromString(TransitionPlanV1.serializer(), encoded))
    }

    @Test
    fun beatsPerBarAndMeterDisagreementDetectThreeFourVsFourFour() {
        val waltz = meteredTrack("waltz", bpm = 151.9, measuredBeatsPerBar = 3, metadataBeatsPerBar = 4)
        val common = meteredTrack("common", bpm = 150.0, measuredBeatsPerBar = 4, metadataBeatsPerBar = 4)
        val otherCommon = meteredTrack("common2", bpm = 124.0, measuredBeatsPerBar = 4)
        val tooFewDownbeats = meteredTrack("short-db", bpm = 120.0, measuredBeatsPerBar = 3, downbeatLimit = 4)
        val alternatingBeats = listOf(0L, 500L, 1000L, 1500L, 2000L, 2500L, 3000L, 3500L, 4000L, 4500L, 5000L, 5500L, 6000L, 6500L)
        val inconsistent = TrackAnalysisV3(
            trackId = "inconsistent",
            durationMs = 10_000L,
            analysisLevel = AnalysisLevel.FULL,
            bpm = 120.0,
            beatsMs = alternatingBeats,
            downbeatsMs = listOf(0L, 1_500L, 3_500L, 5_000L, 7_000L), // 3, 4, 3, 4 beats (50% < 70%)
        )

        assertEquals(3, TrackSignalOps.beatsPerBar(waltz))
        assertEquals(4, TrackSignalOps.beatsPerBar(common))
        assertNull(TrackSignalOps.beatsPerBar(tooFewDownbeats))
        assertNull(TrackSignalOps.beatsPerBar(inconsistent))

        assertTrue(TrackSignalOps.meterDisagreement(waltz, common))
        assertFalse(TrackSignalOps.meterDisagreement(common, otherCommon))
        assertFalse(TrackSignalOps.meterDisagreement(tooFewDownbeats, common))
        assertFalse(TrackSignalOps.meterDisagreement(inconsistent, common))
    }

    @Test
    fun pickupToBuildFiresForLongPayoffHorizonsAndThreeFourVsFourFourWithZeroSilentAdvance() {
        // 1. >8-bar payoff horizon (12-bar intro -> verse) on wide tempo gap.
        val outWide = meteredTrack("out-wide", bpm = 112.0, measuredBeatsPerBar = 4)
        val inLongIntro = meteredTrack("in-long-intro", bpm = 90.0, measuredBeatsPerBar = 4, openingMs = 1_150L, introBars = 12)
        val wideReq = PlannerRequest(1L, outWide, inLongIntro, djLevel = DjLevel.CLUB, positionMs = 0L, preferNoStemVariant = true)
        val wideCandidates = ClubEnginePlanner.generateCandidates(wideReq, BuiltInRecipeCatalog.entries).candidates
        val widePickup = assertNotNull(
            wideCandidates.firstOrNull { it.recipeParams["pickupToBuild"] == 1.0 },
            "expected pickupToBuild candidate for 12-bar intro->verse horizon",
        )
        assertEquals(inLongIntro.silentIntroEndMs, widePickup.frozenEntryMs)
        val wideSilentAdv = widePickup.recipeParams["silentAdvanceMs"] ?: Double.POSITIVE_INFINITY
        assertTrue(wideSilentAdv <= 50.0, "expected <=50ms anti-click lead, got $wideSilentAdv")
        assertTrue("Pickup-to-build structural handover" in widePickup.placementReasons)
        assertTrue("Incoming opening preserved" in widePickup.placementReasons)
        val wideReport = AcousticMixVerifier.verify(wideReq, widePickup, EnvelopeAcousticProbeProvider)
        assertTrue(wideReport.hardDefects.isEmpty(), "expected 0 hard defects, got ${wideReport.hardDefects}")
        assertEquals(0.0, wideReport.metrics["highMidHoleSec"] ?: -1.0, 1e-6)

        // 2. 3/4 -> 4/4 with close BPMs (151.9 -> 150.0): CLEAN_PHRASE_HANDOVER admitted,
        // pickupToBuild has silentAdvanceMs == 0 and highMidHoleSec == 0.0, and outscores beat-matched clash.
        val waltzOut = meteredTrack("waltz-152", bpm = 151.9, measuredBeatsPerBar = 3, metadataBeatsPerBar = 4)
        val commonIn = meteredTrack("common-150", bpm = 150.0, measuredBeatsPerBar = 4, openingMs = 2_000L, introBars = 8)
        val meterReq = PlannerRequest(2L, waltzOut, commonIn, djLevel = DjLevel.CLUB, positionMs = 0L, preferNoStemVariant = true)
        val meterPortfolio = PairPlanner.planPortfolio(meterReq, maxCandidates = 3)
        val meterCandidates = ClubEnginePlanner.generateCandidates(meterReq, BuiltInRecipeCatalog.entries).candidates
        val meterPickup = assertNotNull(
            meterCandidates.firstOrNull { it.recipeParams["pickupToBuild"] == 1.0 },
            "expected pickupToBuild on 3/4 -> 4/4 close-BPM pair",
        )
        val meterSilentAdv = meterPickup.recipeParams["silentAdvanceMs"] ?: Double.POSITIVE_INFINITY
        assertTrue(meterSilentAdv <= 50.0, "expected <=50ms anti-click lead, got $meterSilentAdv")
        val meterReport = AcousticMixVerifier.verify(meterReq, meterPickup, EnvelopeAcousticProbeProvider)
        assertTrue(meterReport.hardDefects.isEmpty())
        assertEquals(0.0, meterReport.metrics["highMidHoleSec"] ?: -1.0, 1e-6)

        val multiBarBlend = assertNotNull(
            meterCandidates.firstOrNull { it.choreography?.technique == DjTechnique.PHRASE_BLEND && it.choreography.beatMatched },
        )
        val scoredBoth = MaestroJointRanker.rank(meterReq, listOf(multiBarBlend, meterPickup), limit = 3)
        val scoredBlend = scoredBoth.first { it.choreography?.technique == DjTechnique.PHRASE_BLEND }
        val scoredPickup = scoredBoth.first { it.recipeParams["pickupToBuild"] == 1.0 }
        assertTrue((scoredBlend.scoreParts["meterClashCost"] ?: 0.0) < -0.05, "expected meterClashCost penalty: ${scoredBlend.scoreParts}")
        assertNull(scoredPickup.scoreParts["meterClashCost"])
        assertTrue(
            scoredPickup.scoreParts.getValue("musical") > scoredBlend.scoreParts.getValue("musical"),
            "pickupToBuild (${scoredPickup.scoreParts["musical"]}) should outscore 3/4-vs-4/4 beat-matched clash (${scoredBlend.scoreParts["musical"]})",
        )
        assertNotNull(meterPortfolio.winner)

        // 3. 4/4 -> 4/4 close BPMs remain invariant: no CLEAN_PHRASE_HANDOVER, no meterClashCost.
        val controlOut = meteredTrack("c-out", bpm = 124.0, measuredBeatsPerBar = 4)
        val controlIn = meteredTrack("c-in", bpm = 126.0, measuredBeatsPerBar = 4)
        val controlWinner = assertNotNull(
            PairPlanner.planPortfolio(PlannerRequest(3L, controlOut, controlIn, djLevel = DjLevel.CLUB, positionMs = 0L, preferNoStemVariant = true)).winner,
        )
        assertFalse("meterClashCost" in controlWinner.scoreParts)
        assertNotEquals(DjTechnique.CLEAN_PHRASE_HANDOVER, controlWinner.choreography?.technique)
    }

    @Test
    fun leadInEvidenceUnknownEmitsUnknownReasonAndUnwarpedPulseClashFlagsFlams() {
        // Missing per-beat bass evidence -> UNKNOWN, never "Both decks active: brief rise".
        val aNoBass = meteredTrack("a-nobass", bpm = 112.0, measuredBeatsPerBar = 4, vocalLevel = 0.02f)
            .copy(perBeatSubBassRmsDb = emptyList())
        val bNoBass = meteredTrack("b-nobass", bpm = 90.0, measuredBeatsPerBar = 4, openingMs = 1_150L, vocalLevel = 0.02f)
            .copy(perBeatSubBassRmsDb = emptyList())
        val unknownReq = PlannerRequest(1L, aNoBass, bNoBass, djLevel = DjLevel.CLUB, positionMs = 0L, preferNoStemVariant = true)
        val unknownStructural = ClubEnginePlanner.generateCandidates(unknownReq, BuiltInRecipeCatalog.entries).candidates
            .filter { it.recipeParams["structuralPhraseExchange"] == 1.0 && it.recipeParams["pickupToBuild"] != 1.0 }
        assertTrue(unknownStructural.isNotEmpty())
        assertTrue(unknownStructural.all { it.recipeParams["structuralBriefRise"] == 1.0 })
        assertTrue(unknownStructural.all { "Lead-in evidence unknown: brief rise" in it.placementReasons })
        assertTrue(unknownStructural.none { "Both decks active: brief rise" in it.placementReasons })

        // Complete active vocal/sub-bass evidence (aActive keeps quiet phrase closures so closures pass
        // exitBlocked, while strong sub-bass across both decks makes both decks OBSERVED_ACTIVE) ->
        // emits "Both decks active: brief rise".
        val aActive = meteredTrack("a-act", bpm = 112.0, measuredBeatsPerBar = 4, vocalLevel = 0.02f)
        val bActive = meteredTrack("b-act", bpm = 90.0, measuredBeatsPerBar = 4, openingMs = 1_150L, vocalLevel = 0.8f)
        val activeReq = PlannerRequest(2L, aActive, bActive, djLevel = DjLevel.CLUB, positionMs = 0L, preferNoStemVariant = true)
        val activeStructural = ClubEnginePlanner.generateCandidates(activeReq, BuiltInRecipeCatalog.entries).candidates
            .filter { it.recipeParams["structuralPhraseExchange"] == 1.0 && it.recipeParams["pickupToBuild"] != 1.0 }
        assertTrue(activeStructural.isNotEmpty())
        assertTrue(activeStructural.all { "Both decks active: brief rise" in it.placementReasons })

        // Advisory un-warped pulse flam visibility when uncarved sub-bass beats disagree by > 35 ms.
        val out120 = meteredTrack("out-120", bpm = 120.0, measuredBeatsPerBar = 4)
        val in100 = meteredTrack("in-100", bpm = 100.0, measuredBeatsPerBar = 4)
        val uncarved = TransitionPlanV1(
            planId = "unwarped-uncarved",
            generation = 1L,
            outTrackId = "out-120",
            inTrackId = "in-100",
            djLevel = DjLevel.CLUB,
            geometry = TransitionGeometry.STRAIGHT,
            frozenExitMs = 100_000L,
            frozenEntryMs = 0L,
            swapDownbeatMs = 104_000L,
            overlapDurationMs = 8_000L,
            barDurationMs = 2_000L,
            recipeId = "S5",
            recipeName = "Uncarved",
            recipeParams = mapOf("incomingHoldSec" to 0.0),
            choreography = Vc108Choreography(DjTechnique.CLEAN_PHRASE_HANDOVER, beatMatched = false, bassSwap = false),
        )
        val carved = uncarved.copy(
            planId = "unwarped-carved",
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 0.0, "structuralPhraseExchange" to 1.0),
            choreography = Vc108Choreography(
                DjTechnique.CLEAN_PHRASE_HANDOVER,
                beatMatched = false,
                bassSwap = true,
                bassEdges = listOf(LinkedBassEdge(4_000L, DeckTarget.IN)),
            ),
        )
        val flamReq = PlannerRequest(3L, out120, in100, djLevel = DjLevel.CLUB, positionMs = 0L)
        val flamRanked = MaestroJointRanker.rank(flamReq, listOf(uncarved, carved), limit = 3)
        val scoredUncarved = flamRanked.first { it.planId == "unwarped-uncarved" }
        val scoredCarved = flamRanked.first { it.planId == "unwarped-carved" }
        assertTrue((scoredUncarved.scoreParts["unwarpedPulseClashSec"] ?: 0.0) > 0.6, "${scoredUncarved.scoreParts}")
        assertTrue((scoredUncarved.scoreParts["unwarpedPulseClashCost"] ?: 0.0) < 0.0, "${scoredUncarved.scoreParts}")
        assertNull(scoredCarved.scoreParts["unwarpedPulseClashCost"], "carved bass swap must not incur flam penalty")
    }
}
