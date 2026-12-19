package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * vc103 Phase 2 acceptance contracts:
 *  - anti-cowardice: no S5 / unbeatmatched C2 on beatmatchable CLUB/FESTIVAL pairs,
 *  - energy arc: a high-energy outgoing build lands on Track B's buildup/groove, not its mellow intro.
 */
class Vc103Phase2ContractTest {

    private fun track(
        id: String,
        bpm: Double,
        gridConf: Float = 0.90f,
        durationMs: Long = 180_000L,
        energyCurve: List<Float>? = null,
        sections: List<StructureSectionV3>? = null,
    ): TrackAnalysisV3 {
        val beatMs = (60_000.0 / bpm).toLong()
        val barMs = beatMs * 4L
        val resolved = sections ?: listOf(
            StructureSectionV3(0L, 32_000L, type = SectionType.INTRO, energy = 0.55f),
            StructureSectionV3(32_000L, 152_000L, type = SectionType.CHORUS, energy = 0.80f),
            StructureSectionV3(152_000L, durationMs, type = SectionType.OUTRO, energy = 0.65f),
        )
        return TrackAnalysisV3(
            trackId = id,
            durationMs = durationMs,
            analysisLevel = AnalysisLevel.FULL,
            bpm = bpm,
            gridConfidence = gridConf,
            beatsMs = (0L until durationMs step beatMs).toList(),
            downbeatsMs = (0L until durationMs step barMs).toList(),
            keyCamelot = "8A",
            keyConfidence = 0.85f,
            energyCurve = energyCurve ?: List((durationMs / 1_000L).toInt()) { 0.75f },
            vocalPresence50fps = List((durationMs / 20L).toInt()) { 0.05f },
            structure = SongStructureV3(
                sections = resolved,
                phrases = (0L until durationMs step barMs * 8L).mapIndexed { i, t -> PhraseBoundaryV3(t, i * 8) },
            ),
            silentIntroEndMs = 0L,
            audibleEndMs = durationMs,
        )
    }

    private fun plan(level: DjLevel, outBpm: Double, inBpm: Double, grid: Float = 0.90f): TransitionPlanV1 =
        assertIs<MixOutcome.Ok<TransitionPlanV1>>(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 1L,
                    outTrack = track("out-$level", outBpm, grid),
                    inTrack = track("in-$level", inBpm, grid),
                    djLevel = level,
                    positionMs = 0L,
                    preferNoStemVariant = true,
                ),
            ),
        ).value

    @Test
    fun beatmatchableClubAndFestivalPairsNeverPickS5OrUnbeatmatchedC2() {
        // Both ΔBPM 0% and ΔBPM 8% are inside CLUB (9%) / FESTIVAL (12%) tempo reach.
        for (level in listOf(DjLevel.CLUB, DjLevel.FESTIVAL)) {
            for ((outBpm, inBpm) in listOf(124.0 to 124.0, 124.0 to 134.0)) {
                val chosen = plan(level, outBpm, inBpm)
                assertTrue(chosen.recipeId != "S5", "$level $outBpm->$inBpm must never pick S5, got ${chosen.recipeId}")
                assertTrue(chosen.recipeId != "C2", "$level $outBpm->$inBpm must never pick unbeatmatched C2, got ${chosen.recipeId}")
                assertTrue(
                    BuiltInRecipeCatalog.byId(chosen.recipeId)?.requiresBeatMatch == true,
                    "$level $outBpm->$inBpm picked non-beatmatched ${chosen.recipeId}",
                )
            }
        }
    }

    @Test
    fun clubRecoveryOnBeatmatchablePairDoesNotFallBackToASubtleRecipe() {
        val request = PlannerRequest(
            generation = 1L,
            outTrack = track("lr-out", 124.0),
            inTrack = track("lr-in", 124.0),
            djLevel = DjLevel.CLUB,
            positionMs = 99_500L,
        )
        val exit = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.planLastResortMusicalExit(request)).value
        assertTrue(exit.choreography?.beatMatched == true)
        assertTrue(!exit.isLastResort)
        assertEquals(null, com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard.modeRefusal(
            DjLevel.CLUB, exit.recipeId, exit.choreography?.technique))
    }

    @Test
    fun highEnergyOutgoingSkipsMellowIntroAndLandsOnIncomingGroove() {
        val out = track(
            "energy-out", 120.0,
            sections = listOf(
                StructureSectionV3(0L, 120_000L, type = SectionType.VERSE, energy = 0.82f),
                StructureSectionV3(120_000L, 128_000L, type = SectionType.BUILD, energy = 0.90f),
                StructureSectionV3(128_000L, 180_000L, type = SectionType.OUTRO, energy = 0.85f),
            ),
        )
        val inBars: (Int) -> Long = { bars -> bars * 2_000L }
        val inn = track(
            "energy-in", 120.0,
            energyCurve = List(180) { sec ->
                when {
                    sec < 6 -> 0.30f
                    sec < 8 -> 0.45f + (sec - 6) * 0.10f // 12s..16s verified rising buildup
                    else -> 0.78f
                }
            },
            sections = listOf(
                StructureSectionV3(inBars(0), inBars(6), type = SectionType.INTRO, energy = 0.30f),
                StructureSectionV3(inBars(6), inBars(8), type = SectionType.BUILD, energy = 0.60f),
                StructureSectionV3(inBars(8), inBars(24), type = SectionType.CHORUS, energy = 0.78f),
                StructureSectionV3(inBars(24), inBars(72), type = SectionType.VERSE, energy = 0.74f),
                StructureSectionV3(inBars(72), inBars(90), type = SectionType.OUTRO, energy = 0.60f),
            ),
        )
        val request = PlannerRequest(
            generation = 1L,
            outTrack = out,
            inTrack = inn,
            djLevel = DjLevel.CLUB,
            positionMs = 0L,
            preferNoStemVariant = true,
        )
        val chosen = assertIs<MixOutcome.Ok<TransitionPlanV1>>(PairPlanner.plan(request)).value
        assertTrue(
            chosen.frozenEntryMs >= inBars(4),
            "high-energy outgoing must skip the mellow 0..${inBars(6)}ms intro, got entry ${chosen.frozenEntryMs}ms (${chosen.recipeId})",
        )
        assertTrue(
            chosen.placementReasons.none { "cliff" in it },
            "must not pay the mellow-intro cliff penalty, got ${chosen.placementReasons}",
        )
        assertEquals(true, BuiltInRecipeCatalog.byId(chosen.recipeId)?.requiresBeatMatch)
    }

    @Test
    fun mellowIntroFixtureLandsOnGrooveNeverInsideQuietOpening() {
        // 120 BPM => 2_000 ms bars. The curve has one sample per second: the first
        // 24 s (bars 0..11) are muffled (0.05), seconds 24..28 lift, and 28 s onward
        // is the real groove (0.90). The VERSE at 24 s advertises a quantised energy
        // of 1.0, which must not be trusted while the measured curve is still quiet.
        val barMs = 2_000L
        val out = track(
            "cliff-out", 120.0,
            sections = listOf(
                StructureSectionV3(0L, 140_000L, type = SectionType.VERSE, energy = 0.85f),
                StructureSectionV3(140_000L, 148_000L, type = SectionType.BUILD, energy = 0.90f),
                StructureSectionV3(148_000L, 180_000L, type = SectionType.OUTRO, energy = 0.80f),
            ),
        )
        val inn = track(
            "cliff-in", 120.0,
            energyCurve = List(180) { sec ->
                when {
                    sec < 24 -> 0.05f
                    sec < 26 -> 0.30f
                    sec < 28 -> 0.55f
                    else -> 0.90f
                }
            },
            sections = listOf(
                StructureSectionV3(0L, 24_000L, type = SectionType.INTRO, energy = 0.05f),
                StructureSectionV3(24_000L, 32_000L, type = SectionType.VERSE, energy = 1.0f),
                StructureSectionV3(32_000L, 140_000L, type = SectionType.CHORUS, energy = 0.90f),
                StructureSectionV3(140_000L, 180_000L, type = SectionType.OUTRO, energy = 0.70f),
            ),
        )
        val chosen = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 1L, outTrack = out, inTrack = inn, djLevel = DjLevel.FESTIVAL,
                    positionMs = 0L, preferNoStemVariant = true,
                ),
            ),
        ).value
        // vc162: B may start in its quiet intro, but it must take over on the groove, while A still carries
        // the music. What stays forbidden is B being in charge of the mix during the quiet opening.
        val takeoverMs = chosen.incomingAt((chosen.swapDownbeatMs - chosen.frozenExitMs).toDouble()).toLong()
        assertTrue(
            takeoverMs >= 24_000L,
            "must never take over inside the quiet 0..24000ms intro, got ${takeoverMs}ms (${chosen.recipeId})",
        )
        val takeoverEnergy = TrackSignalOps.meanEnergyInWindow(inn, takeoverMs, takeoverMs + 4L * barMs)
            ?: error("No measured takeover energy for ${takeoverMs}ms")
        assertTrue(
            takeoverEnergy >= 0.58,
            "takeover at ${takeoverMs}ms must carry >= 0.58 energy, got $takeoverEnergy (${chosen.recipeId})",
        )
        assertTrue(
            chosen.placementReasons.none { "cliff" in it },
            "groove landing must not pay the mellow-intro cliff penalty, got ${chosen.placementReasons}",
        )
    }

    @Test
    fun beatMatchedSectionEndReleaseSnapsToDownbeat() {
        val barMs = 2_000L
        val offGridEnd = 160_137L // 137 ms past the 160000 ms downbeat
        val out = track(
            "snap-out", 120.0,
            sections = listOf(
                StructureSectionV3(0L, 32_000L, type = SectionType.INTRO, energy = 0.60f),
                StructureSectionV3(32_000L, 120_000L, type = SectionType.VERSE, energy = 0.80f),
                StructureSectionV3(120_000L, offGridEnd, type = SectionType.CHORUS, energy = 0.90f),
                StructureSectionV3(offGridEnd, 180_000L, type = SectionType.OUTRO, energy = 0.70f),
            ),
        )
        val request = PlannerRequest(
            generation = 1L, outTrack = out, inTrack = track("snap-in", 120.0),
            djLevel = DjLevel.CLUB, positionMs = 0L, preferNoStemVariant = true,
        )
        val releases = CandidateGenerator.generateForRecipe(
            request, BuiltInRecipeCatalog.S1, barMs, barMs, 0.0,
        ).filter { it.exitReasonTag == "Release at section end" }
        assertTrue(releases.isNotEmpty(), "expected a section-end release candidate")
        // Every release for a beat-matched recipe must already be on the downbeat grid.
        assertTrue(
            releases.all { it.exitMs % barMs == 0L },
            "beat-matched releases must sit on the downbeat grid, got ${releases.map { it.exitMs }}",
        )
        // The off-grid section end must actually generate a snapped release (never the raw time).
        assertTrue(
            releases.any { c ->
                val raw = offGridEnd - c.overlapBars * barMs
                c.exitMs == TrackSignalOps.snapToDownbeat(out, raw, barMs) && c.exitMs != raw
            },
            "off-grid section end $offGridEnd must yield a snapped release, got ${releases.map { it.exitMs }}",
        )
        assertTrue(
            releases.none { it.exitMs == offGridEnd - it.overlapBars * barMs },
            "raw off-grid release must not survive",
        )
    }

    @Test
    fun vocalHeavyClubPairsPlanNormallyWithoutLastResort() {
        val outVocals = List(9_000) { 0.72f }
        // Loud for the first bar (so the entry gate is exercised), then an essentially
        // instrumental bed: simultaneous unmitigated lead vocals last ~1 s, below 1.5 s.
        val inVocals = List(9_000) { i -> if (i < 50) 0.62f else 0.02f }
        val catalog = listOf(BuiltInRecipeCatalog.S2, BuiltInRecipeCatalog.C1, BuiltInRecipeCatalog.C4)
        for ((id, inKey) in listOf("vocal-a" to "8A", "tritone-a" to "2A")) {
            val out = track(
                "$id-out", 120.0,
                sections = listOf(
                    StructureSectionV3(0L, 140_000L, type = SectionType.VERSE, energy = 0.82f),
                    StructureSectionV3(140_000L, 160_000L, type = SectionType.CHORUS, energy = 0.88f),
                    StructureSectionV3(160_000L, 180_000L, type = SectionType.OUTRO, energy = 0.70f),
                ),
            ).copy(vocalPresence50fps = outVocals)
            val inn = track(
                "$id-in", 120.0,
                sections = listOf(
                    StructureSectionV3(0L, 20_000L, type = SectionType.INTRO, energy = 0.60f),
                    StructureSectionV3(20_000L, 160_000L, type = SectionType.VERSE, energy = 0.80f),
                    StructureSectionV3(160_000L, 180_000L, type = SectionType.OUTRO, energy = 0.65f),
                ),
            ).copy(keyCamelot = inKey, keyConfidence = 0.10f, vocalPresence50fps = inVocals)
            val chosen = assertIs<MixOutcome.Ok<TransitionPlanV1>>(
                PairPlanner.plan(
                    PlannerRequest(
                        generation = 1L, outTrack = out, inTrack = inn, djLevel = DjLevel.CLUB,
                        positionMs = 0L, preferNoStemVariant = true,
                    ),
                    catalog,
                ),
            ).value
            assertTrue(!chosen.isLastResort, "$id must not fall back to last resort")
            assertEquals(
                true, BuiltInRecipeCatalog.byId(chosen.recipeId)?.requiresBeatMatch,
                "$id must pick a beat-matched recipe, got ${chosen.recipeId}",
            )
        }
    }
}
