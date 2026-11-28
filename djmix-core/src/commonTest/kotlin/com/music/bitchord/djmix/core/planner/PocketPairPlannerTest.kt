package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PocketPairPlannerTest {

    private fun chromaC(): List<Float> = listOf(1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
    private fun chromaFSharp(): List<Float> = listOf(0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f)
    private fun chromaG(): List<Float> = listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f)

    private fun makeTrack(
        id: String,
        bpm: Double = 120.0,
        durationMs: Long = 180_000L,
        key: String = "8A",
        sections: List<StructureSectionV3> = emptyList(),
        builds: List<TimeRangeMs> = emptyList(),
        drops: List<DropEventV3> = emptyList(),
        vocalFrames: List<Float> = List((durationMs / 20L).toInt()) { 0.05f },
        energyCurve: List<Float> = List((durationMs / 1_000L).toInt()) { 0.75f },
        barChroma12: List<List<Float>> = emptyList(),
    ): TrackAnalysisV3 {
        val beatMs = (60_000.0 / bpm).toLong()
        val barMs = beatMs * 4L
        val beats = (0L until durationMs step beatMs).toList()
        val downs = (0L until durationMs step barMs).toList()
        val phrases = (0L until durationMs step barMs * 8L).mapIndexed { i, t -> PhraseBoundaryV3(t, i * 8) }
        val resolvedSections = sections.ifEmpty {
            listOf(
                StructureSectionV3(0L, 16_000L, type = SectionType.INTRO, energy = 0.65f),
                StructureSectionV3(16_000L, 152_000L, type = SectionType.CHORUS, energy = 0.80f),
                StructureSectionV3(152_000L, durationMs, type = SectionType.OUTRO, energy = 0.65f),
            )
        }
        return TrackAnalysisV3(
            trackId = id,
            durationMs = durationMs,
            analysisLevel = AnalysisLevel.FULL,
            bpm = bpm,
            gridConfidence = 0.90f,
            beatsMs = beats,
            downbeatsMs = downs,
            keyCamelot = key,
            keyConfidence = 0.88f,
            energyCurve = energyCurve,
            vocalPresence50fps = vocalFrames,
            structure = SongStructureV3(
                sections = resolvedSections,
                phrases = phrases,
                builds = builds,
                drops = drops,
                barChroma12 = barChroma12,
            ),
            silentIntroEndMs = 0L,
            audibleEndMs = durationMs,
        )
    }

    @Test
    fun localChromaClashRoutesToDrumBridgeC1OrEchoS4() {
        val barCount = 90
        val outTrack = makeTrack(
            id = "clash-out",
            key = "8A",
            barChroma12 = List(barCount) { chromaC() },
        )
        val inTrack = makeTrack(
            id = "clash-in",
            key = "9A", // globally compatible Camelot (0.88), locally tritone clash (effectiveHarmony < 0.35)
            barChroma12 = List(barCount) { chromaFSharp() },
        )

        // With 4-stems available at CLUB, C1 (Drum swap) solves the key clash.
        val stemmedPlan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 1L,
                    outTrack = outTrack,
                    inTrack = inTrack,
                    djLevel = DjLevel.CLUB,
                    positionMs = 0L,
                    preferNoStemVariant = false,
                ),
            ),
        ).value
        assertEquals("C1", stemmedPlan.recipeId, "Expected C1 drum bridge on local tritone clash, got ${stemmedPlan.recipeId}")

        // Without stems at SUBTLE, S4 (Echo out) solves the key clash over S1/S2/S3.
        val noStemSubtle = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 2L,
                    outTrack = outTrack,
                    inTrack = inTrack,
                    djLevel = DjLevel.SUBTLE,
                    positionMs = 0L,
                    preferNoStemVariant = true,
                ),
            ),
        ).value
        assertEquals("S4", noStemSubtle.recipeId, "Expected S4 echo out without stems at SUBTLE, got ${noStemSubtle.recipeId}")

        // Without stems at CLUB, S4 or C2 solves the key clash (never unfiltered harmonic blends).
        val noStemClub = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 3L,
                    outTrack = outTrack,
                    inTrack = inTrack,
                    djLevel = DjLevel.CLUB,
                    positionMs = 0L,
                    preferNoStemVariant = true,
                ),
            ),
        ).value
        // vc103: unbeatmatched C2 is hard-banned on beatmatchable CLUB pairs; the
        // beat-locked C1 echo no-stem variant (or S4 echo-out) handles the clash.
        assertTrue(
            noStemClub.recipeId in setOf("S4", "C1"),
            "Expected beatlocked S4 or C1 without stems at CLUB on local tritone clash, got ${noStemClub.recipeId}",
        )
    }

    @Test
    fun vocalPocketAlignsOutVocalEndDirectlyBeforeInLeadVocal() {
        val barMs = 2_000L
        val beatMs = 500L
        val durationMs = 180_000L
        // Outgoing vocal runs up to 152_000L (4 bars after 144_000L exit) then drops to 0.
        val outVocals = List((durationMs / 20L).toInt()) { i ->
            val tMs = i * 20L
            if (tMs in 16_000L until 152_000L) 0.80f else 0.0f
        }
        val outTrack = makeTrack(
            id = "pocket-out",
            durationMs = durationMs,
            vocalFrames = outVocals,
            sections = listOf(
                StructureSectionV3(0L, 16_000L, type = SectionType.INTRO, energy = 0.65f),
                StructureSectionV3(16_000L, 144_000L, type = SectionType.CHORUS, energy = 0.80f, vocal = 0.8f),
                StructureSectionV3(144_000L, durationMs, type = SectionType.OUTRO, energy = 0.70f),
            ),
        )
        // Incoming track has a 12-bar instrumental intro [0, 24_000L), then lead vocal starts at 24_000L.
        val inVocals = List((durationMs / 20L).toInt()) { i ->
            val tMs = i * 20L
            if (tMs >= 24_000L) 0.85f else 0.0f
        }
        val inTrack = makeTrack(
            id = "pocket-in",
            durationMs = durationMs,
            vocalFrames = inVocals,
            sections = listOf(
                StructureSectionV3(0L, 24_000L, type = SectionType.INTRO, energy = 0.65f),
                StructureSectionV3(24_000L, 120_000L, type = SectionType.VERSE, energy = 0.75f, vocal = 0.85f),
                StructureSectionV3(120_000L, durationMs, type = SectionType.OUTRO, energy = 0.65f),
            ),
        )

        assertEquals(24_000L, TrackSignalOps.firstLeadVocalMs(inTrack))
        assertTrue(152_000L in TrackSignalOps.vocalPhraseEndAnchors(outTrack, 140_000L, 160_000L))

        val request = PlannerRequest(
            generation = 4L,
            outTrack = outTrack,
            inTrack = inTrack,
            djLevel = DjLevel.CLUB,
            positionMs = 0L,
            preferNoStemVariant = true,
        )
        val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
            PairPlanner.plan(request, listOf(BuiltInRecipeCatalog.S1)),
        ).value

        // Outgoing vocal ends at 152_000L; incoming lead vocal starts at 24_000L.
        // Mapped into mix time: (152_000 - exit) vs (24_000 - entry).
        val outVocalEndMixMs = 152_000L - plan.frozenExitMs
        val inLeadMixMs = 24_000L - plan.frozenEntryMs
        val deltaMs = outVocalEndMixMs - inLeadMixMs
        assertTrue(
            deltaMs in (-2L * beatMs)..0L,
            "Expected outgoing vocal end within [-2 beats, 0] of incoming lead vocal, got delta=${deltaMs}ms " +
                "(exit=${plan.frozenExitMs}, entry=${plan.frozenEntryMs})",
        )
        assertTrue(
            plan.placementReasons.any { it.contains("vocal-pocket handover") },
            "Expected 'vocal-pocket handover' in reasons=${plan.placementReasons}",
        )

        // Direct evaluator check: aligned candidate receives the +0.32 handover bonus over intro bar 1.
        val alignedCand = TransitionCandidate(
            exitMs = 144_000L,
            entryMs = 16_000L,
            swapMs = 152_000L,
            overlapBars = 8,
            overlapDurationMs = 8 * barMs,
            barDurationMs = barMs,
            geometry = TransitionGeometry.STRAIGHT,
            entryReasonTag = CandidateGenerator.ENTRY_VOCAL_RUNWAY_TAG,
        )
        val unalignedCand = alignedCand.copy(entryMs = 0L, entryReasonTag = "Entry at intro bar 1")
        val alignedVerdict = assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(request, alignedCand, BuiltInRecipeCatalog.S1, 0.0, 1.0),
        )
        val unalignedVerdict = assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(request, unalignedCand, BuiltInRecipeCatalog.S1, 0.0, 1.0),
        )
        assertTrue("vocal-pocket handover" in alignedVerdict.reasons)
        assertTrue(
            alignedVerdict.components.exitScore - unalignedVerdict.components.exitScore >= 0.319,
            "Expected +0.32 handover exitScore boost, got ${alignedVerdict.components.exitScore - unalignedVerdict.components.exitScore}",
        )
    }

    @Test
    fun earnedSkipAllowsPreChorusEntryWhenSynergyHighButBlocksForPlainFade() {
        val durationMs = 180_000L
        // Outgoing track has vocal phrase ending at 152_000L and climax/chorus ending at 160_000L.
        val outVocals = List((durationMs / 20L).toInt()) { i ->
            val tMs = i * 20L
            if (tMs in 16_000L until 152_000L) 0.80f else 0.0f
        }
        val outTrack = makeTrack(
            id = "earned-out",
            durationMs = durationMs,
            vocalFrames = outVocals,
            energyCurve = List(180) { 0.82f },
            sections = listOf(
                StructureSectionV3(0L, 16_000L, type = SectionType.INTRO, energy = 0.70f),
                StructureSectionV3(16_000L, 144_000L, type = SectionType.CHORUS, energy = 0.82f, vocal = 0.80f),
                StructureSectionV3(144_000L, durationMs, type = SectionType.OUTRO, energy = 0.75f),
            ),
        )
        // Incoming track: ambient intro [0..8s), Verse 1 [8s..24s), Pre-Chorus [24s..32s), Chorus 1 [32s..64s) with lead vocal at 32s.
        val inVocals = List((durationMs / 20L).toInt()) { i ->
            val tMs = i * 20L
            when {
                tMs >= 32_000L -> 0.85f
                tMs in 8_000L until 24_000L -> 0.30f // light verse texture (< 0.35 entry trigger)
                else -> 0.0f
            }
        }
        val inEnergy = List(180) { sec ->
            when {
                sec < 8 -> 0.25f
                sec < 24 -> 0.55f
                sec < 32 -> 0.75f
                else -> 0.85f
            }
        }
        val inTrack = makeTrack(
            id = "earned-in",
            durationMs = durationMs,
            vocalFrames = inVocals,
            energyCurve = inEnergy,
            sections = listOf(
                StructureSectionV3(0L, 8_000L, type = SectionType.INTRO, energy = 0.25f),
                StructureSectionV3(8_000L, 24_000L, type = SectionType.VERSE, energy = 0.55f, vocal = 0.38f),
                StructureSectionV3(24_000L, 32_000L, type = SectionType.PRE_CHORUS, energy = 0.75f, vocal = 0.05f),
                StructureSectionV3(32_000L, 96_000L, type = SectionType.CHORUS, energy = 0.85f, vocal = 0.85f),
                StructureSectionV3(96_000L, durationMs, type = SectionType.OUTRO, energy = 0.65f),
            ),
        )

        // vc103: plain fade (S5) is hard-banned on a beatmatchable CLUB pair — the planner
        // must never chicken out into an unbeatmatched fade.
        val plainFadeClub = PairPlanner.plan(
            PlannerRequest(
                generation = 10L,
                outTrack = outTrack,
                inTrack = inTrack,
                djLevel = DjLevel.CLUB,
                positionMs = 0L,
                preferNoStemVariant = true,
            ),
            listOf(BuiltInRecipeCatalog.S5),
        )
        assertIs<MixOutcome.Refused>(plainFadeClub, "S5 must be refused on beatmatchable CLUB pairs")

        // SUBTLE still allows S5, and it must NOT skip Verse 1 — stays at intro bar 1.
        val plainFadePlan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 10L,
                    outTrack = outTrack,
                    inTrack = inTrack,
                    djLevel = DjLevel.SUBTLE,
                    positionMs = 0L,
                    preferNoStemVariant = true,
                ),
                listOf(BuiltInRecipeCatalog.S5),
            ),
        ).value
        assertEquals(0L, plainFadePlan.frozenEntryMs, "Plain fade S5 must enter at intro bar 1, got ${plainFadePlan.frozenEntryMs}")

        // SUBTLE mode must also refuse skipping past Verse 1 (0.90 tax + entryAllowed veto).
        val subtlePlan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 11L,
                    outTrack = outTrack,
                    inTrack = inTrack,
                    djLevel = DjLevel.SUBTLE,
                    positionMs = 0L,
                    preferNoStemVariant = true,
                ),
                listOf(BuiltInRecipeCatalog.S1),
            ),
        ).value
        assertEquals(0L, subtlePlan.frozenEntryMs, "SUBTLE must stay at intro bar 1, got ${subtlePlan.frozenEntryMs}")

        // High-synergy CLUB transition (vocal-pocket + energy match + spotlight Pre-Chorus) earns the skip past Verse 1.
        val clubSynergyPlan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 12L,
                    outTrack = outTrack,
                    inTrack = inTrack,
                    djLevel = DjLevel.CLUB,
                    positionMs = 0L,
                    preferNoStemVariant = true,
                ),
                listOf(BuiltInRecipeCatalog.S1),
            ),
        ).value
        assertEquals(24_000L, clubSynergyPlan.frozenEntryMs, "High-synergy CLUB should enter at verified Pre-Chorus 24_000ms")
    }

    @Test
    fun neverExitsAt50PercentEvenOn16BarDropRide() {
        val barMs = 2_000L
        val durationMs = 180_000L
        val safeOutEnd = TrackSignalOps.safeOutEndMs(
            makeTrack(id = "tmp", durationMs = durationMs),
        )
        val hardFloor = (0.62 * safeOutEnd).toLong() // 111_562ms

        // Outgoing track has a 16-bar build from 88_000ms -> 120_000ms (66.7%) into a drop at 120_000ms,
        // plus an outro at 144_000ms..180_000ms. A 16-bar ride would start at 88_000ms (48.9%!).
        val outTrack = makeTrack(
            id = "drop-ride-out",
            durationMs = durationMs,
            builds = listOf(TimeRangeMs(88_000L, 120_000L)),
            drops = listOf(DropEventV3(120_000L, barIndex = 60, strength = 0.95f)),
            sections = listOf(
                StructureSectionV3(0L, 16_000L, type = SectionType.INTRO, energy = 0.55f),
                StructureSectionV3(16_000L, 88_000L, type = SectionType.VERSE, energy = 0.75f),
                StructureSectionV3(88_000L, 120_000L, type = SectionType.BUILD, energy = 0.85f),
                StructureSectionV3(120_000L, 144_000L, type = SectionType.DROP, energy = 0.95f),
                StructureSectionV3(144_000L, durationMs, type = SectionType.OUTRO, energy = 0.75f),
            ),
        )
        val inTrack = makeTrack(
            id = "drop-ride-in",
            durationMs = durationMs,
            builds = listOf(TimeRangeMs(16_000L, 32_000L)),
            drops = listOf(DropEventV3(32_000L, barIndex = 16, strength = 0.95f)),
            sections = listOf(
                StructureSectionV3(0L, 16_000L, type = SectionType.INTRO, energy = 0.55f),
                StructureSectionV3(16_000L, 32_000L, type = SectionType.BUILD, energy = 0.85f),
                StructureSectionV3(32_000L, 96_000L, type = SectionType.DROP, energy = 0.95f),
                StructureSectionV3(96_000L, durationMs, type = SectionType.OUTRO, energy = 0.70f),
            ),
        )
        val request = PlannerRequest(
            generation = 20L,
            outTrack = outTrack,
            inTrack = inTrack,
            djLevel = DjLevel.FESTIVAL,
            positionMs = 0L,
            preferNoStemVariant = true,
        )

        // Direct evaluator check on the 16-bar 48.9% ride candidate: MUST be rejected.
        val ride49 = TransitionCandidate(
            exitMs = 88_000L,
            entryMs = 0L,
            swapMs = 120_000L,
            overlapBars = 16,
            overlapDurationMs = 16 * barMs,
            barDurationMs = barMs,
            geometry = TransitionGeometry.BRIDGE,
            exitReasonTag = CandidateGenerator.BUILD_RIDE_EXIT_TAG,
            entryReasonTag = "Entry aligned to drop",
            isDropAligned = true,
            isBuildToDropRide = true,
            entryDropMs = 32_000L,
        )
        val verdict = assertIs<PlacementVerdict.Rejected>(
            PlacementEvaluator.evaluate(request, ride49, BuiltInRecipeCatalog.F1, 0.0, 1.0),
        )
        assertEquals(RefusalReason.NO_ELIGIBLE_BOUNDARY, verdict.reason)

        // Full planner check across F1, F8, C7, and full catalog: frozenExitMs MUST NEVER be < 0.62 * safeOutEnd.
        for (catalog in listOf(
            listOf(BuiltInRecipeCatalog.F1),
            listOf(BuiltInRecipeCatalog.F8),
            listOf(BuiltInRecipeCatalog.C7),
            BuiltInRecipeCatalog.entries,
        )) {
            when (val outcome = PairPlanner.plan(request, catalog)) {
                is MixOutcome.Ok -> assertTrue(
                    outcome.value.frozenExitMs >= hardFloor,
                    "frozenExitMs=${outcome.value.frozenExitMs} < 0.62*safeOutEnd=$hardFloor (${outcome.value.recipeId})",
                )
                is MixOutcome.Refused -> Unit
                is MixOutcome.Failed -> throw AssertionError("Unexpected failure: ${outcome.message}")
            }
        }
    }

    @Test
    fun tritoneClashPlusVocalOverlapNeverOutscoresCleanBlendInFestivalMode() {
        val barMs = 2_000L
        val durationMs = 180_000L
        val totalBars = 90
        // Outgoing track: vocal+tritone clash inside overlap [148s..158s), clean exit at 144s and clean instrumental fifth at 160s..180s.
        val outVocals = List((durationMs / 20L).toInt()) { i ->
            val tMs = i * 20L
            if (tMs in 148_000L until 158_000L) 0.85f else 0.0f
        }
        val outChroma = List(totalBars) { bar ->
            if (bar in 70 until 80) chromaC() else chromaC()
        }
        val outTrack = makeTrack(
            id = "fest-out",
            durationMs = durationMs,
            key = "8A",
            vocalFrames = outVocals,
            barChroma12 = outChroma,
            drops = listOf(DropEventV3(156_000L, barIndex = 78, strength = 0.9f)),
            sections = listOf(
                StructureSectionV3(0L, 16_000L, type = SectionType.INTRO, energy = 0.65f),
                StructureSectionV3(16_000L, 144_000L, type = SectionType.VERSE, energy = 0.75f),
                StructureSectionV3(144_000L, 160_000L, type = SectionType.CHORUS, energy = 0.85f, vocal = 0.85f),
                StructureSectionV3(160_000L, durationMs, type = SectionType.OUTRO, energy = 0.75f),
            ),
        )
        // Incoming track: bars 0..15 clean G (consonant P5, zero vocal) and bars 16..31 tritone F# + loud vocal in [36s..48s).
        val inVocals = List((durationMs / 20L).toInt()) { i ->
            val tMs = i * 20L
            if (tMs in 36_000L until 48_000L) 0.85f else 0.0f
        }
        val inChroma = List(totalBars) { bar ->
            if (bar in 16 until 32) chromaFSharp() else chromaG()
        }
        val inTrack = makeTrack(
            id = "fest-in",
            durationMs = durationMs,
            key = "9A",
            vocalFrames = inVocals,
            barChroma12 = inChroma,
            drops = listOf(DropEventV3(48_000L, barIndex = 24, strength = 0.9f)),
            sections = listOf(
                StructureSectionV3(0L, 32_000L, type = SectionType.INTRO, energy = 0.75f),
                StructureSectionV3(32_000L, 48_000L, type = SectionType.PRE_CHORUS, energy = 0.85f, vocal = 0.85f),
                StructureSectionV3(48_000L, 120_000L, type = SectionType.DROP, energy = 0.90f),
                StructureSectionV3(120_000L, durationMs, type = SectionType.OUTRO, energy = 0.65f),
            ),
        )
        val request = PlannerRequest(
            generation = 30L,
            outTrack = outTrack,
            inTrack = inTrack,
            djLevel = DjLevel.FESTIVAL,
            positionMs = 0L,
            preferNoStemVariant = true,
        )

        // Compare evaluator score of clashing Festival candidate (F1 on tritone + vocal overlap)
        // vs clean harmonic vocal-free blend (S1 on outro + intro).
        val clashingFestivalCand = TransitionCandidate(
            exitMs = 144_000L,
            entryMs = 32_000L,
            swapMs = 160_000L,
            overlapBars = 8,
            overlapDurationMs = 8 * barMs,
            barDurationMs = barMs,
            geometry = TransitionGeometry.STRAIGHT,
            isDropAligned = true,
            entryDropMs = 48_000L,
        )
        val cleanBlendCand = TransitionCandidate(
            exitMs = 160_000L,
            entryMs = 0L,
            swapMs = 168_000L,
            overlapBars = 8,
            overlapDurationMs = 8 * barMs,
            barDurationMs = barMs,
            geometry = TransitionGeometry.STRAIGHT,
        )
        val camelot = CamelotKey.compatibilityScore(outTrack.keyCamelot, inTrack.keyCamelot, outTrack.keyConfidence, inTrack.keyConfidence)
        val clashVerdict = assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(request, clashingFestivalCand, BuiltInRecipeCatalog.F1, 0.0, camelot),
        )
        val cleanVerdict = assertIs<PlacementVerdict.Accepted>(
            PlacementEvaluator.evaluate(request, cleanBlendCand, BuiltInRecipeCatalog.S1, 0.0, camelot),
        )
        assertTrue(clashVerdict.effectiveHarmony < 0.35, "Expected tritone clash < 0.35, got ${clashVerdict.effectiveHarmony}")
        assertTrue(clashVerdict.effectiveVocalOverlapSec > 2.0, "Expected vocal overlap > 2s, got ${clashVerdict.effectiveVocalOverlapSec}")
        assertTrue(
            cleanVerdict.placementScore > clashVerdict.placementScore,
            "Clean blend (${cleanVerdict.placementScore}) must strictly outscore tritone+vocal clash (${clashVerdict.placementScore})",
        )

        // End-to-end Festival planner must pick a vocal-clean, harmonically clean plan (never the tritone+vocal clash).
        val plan = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.plan(request)).value
        val selectedOverlapStartBar = (plan.frozenEntryMs / barMs).toInt()
        assertTrue(
            plan.frozenEntryMs < 16_000L && abs(plan.frozenExitMs - 144_000L) > 0L || plan.frozenExitMs >= 160_000L,
            "Expected clean placement avoiding 144s+32s tritone/vocal clash, got exit=${plan.frozenExitMs}, entry=${plan.frozenEntryMs}, recipe=${plan.recipeId} (startBar=$selectedOverlapStartBar)",
        )
        assertTrue(plan.frozenExitMs >= 160_000L, "Expected vocal-clean outro exit >= 160_000ms, got ${plan.frozenExitMs}")
    }
}
