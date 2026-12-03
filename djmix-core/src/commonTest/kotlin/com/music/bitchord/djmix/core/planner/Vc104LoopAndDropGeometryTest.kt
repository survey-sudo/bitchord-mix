package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * vc104 Stage 1A: LOOP is a first-class beatmatchable candidate, scoring no longer taxes an
 * eligible loop, and the F1 incoming-drop landing anchor hits the detected drop.
 */
class Vc104LoopAndDropGeometryTest {

    private fun track(
        id: String,
        bpm: Double,
        durationMs: Long = 200_000L,
        gridConf: Float = 0.9f,
        vocal: Float = 0.05f,
        energy: Float = 0.6f,
        energyCurve: List<Float>? = null,
        sections: List<StructureSectionV3>? = null,
        drops: List<DropEventV3> = emptyList(),
    ): TrackAnalysisV3 {
        val beatMs = (60_000.0 / bpm).toLong().coerceAtLeast(200L)
        val barMs = beatMs * 4L
        val beats = (0L until durationMs step beatMs).toList()
        val downs = (0L until durationMs step barMs).toList()
        val phrases = (0L until durationMs step barMs * 8L).mapIndexed { i, t -> PhraseBoundaryV3(t, i * 8) }
        val resolved = sections ?: listOf(
            StructureSectionV3(0L, durationMs / 3L, type = SectionType.INTRO, energy = energy),
            StructureSectionV3(durationMs / 3L, (durationMs * 2L) / 3L, type = SectionType.CHORUS, energy = energy),
            StructureSectionV3((durationMs * 2L) / 3L, durationMs, type = SectionType.OUTRO, energy = energy),
        )
        return TrackAnalysisV3(
            trackId = id, durationMs = durationMs, analysisLevel = AnalysisLevel.FULL,
            bpm = bpm, gridConfidence = gridConf, beatsMs = beats, downbeatsMs = downs,
            keyCamelot = "8A", keyConfidence = 0.85f,
            vocalPresence50fps = List((durationMs / 20L).toInt()) { vocal },
            energyCurve = energyCurve ?: List(200) { energy },
            structure = SongStructureV3(sections = resolved, phrases = phrases, drops = drops),
            silentIntroEndMs = 0L, audibleEndMs = durationMs,
        )
    }

    private fun request(
        out: TrackAnalysisV3,
        inn: TrackAnalysisV3,
        preferNoStem: Boolean = false,
    ) = PlannerRequest(
        generation = 1L, outTrack = out, inTrack = inn,
        djLevel = DjLevel.FESTIVAL, positionMs = 0L, preferNoStemVariant = preferNoStem,
    )

    private fun recipe(id: String): RecipeCatalogEntry =
        checkNotNull(BuiltInRecipeCatalog.byId(id)) { "missing recipe $id" }

    private fun generate(out: TrackAnalysisV3, inn: TrackAnalysisV3, id: String, preferNoStem: Boolean = false):
        List<TransitionCandidate> {
        val req = request(out, inn, preferNoStem)
        val entry = recipe(id)
        return CandidateGenerator.generateForRecipe(
            request = req,
            recipe = entry,
            outBarMs = TrackSignalOps.barDurationMs(out),
            inBarMs = TrackSignalOps.barDurationMs(inn),
            tempoDeltaPct = TrackSignalOps.tempoDeltaPct(out.bpm, inn.bpm),
        )
    }

    // (a) LOOP is generated for a beatmatchable stem recipe even when Track A is sung.
    @Test
    fun stemRecipeGeneratesLoopCandidateEvenOnSungTrack() {
        val out = track("out", 120.0, vocal = 0.9f)
        val inn = track("in", 118.0, vocal = 0.9f)
        val candidates = generate(out, inn, "F3")
        assertTrue(candidates.isNotEmpty(), "F3 should produce candidates")
        assertTrue(
            candidates.any { it.geometry == TransitionGeometry.LOOP },
            "F3 must offer a LOOP candidate (Path B stem-stripped) on a beatmatchable sung pair",
        )
        assertTrue(candidates.any { it.geometry == TransitionGeometry.BRIDGE }, "F3 keeps BRIDGE")
    }

    @Test
    fun dryNoStemRecipeGeneratesLoopOnlyWhereAPhraseLoops() {
        // Silent outro tail with steady energy: Path A loop is eligible.
        val out = track("out", 120.0, vocal = 0.05f, energy = 0.6f)
        val inn = track("in", 120.0, vocal = 0.05f)
        val candidates = generate(out, inn, "S2", preferNoStem = true)
        assertTrue(
            candidates.any { it.geometry == TransitionGeometry.LOOP },
            "S2 dry must offer a LOOP on a silent, steady-energy outro",
        )
    }

    @Test
    fun acapellaAndBassTradeRecipesStayStraight() {
        val out = track("out", 120.0)
        val inn = track("in", 118.0)
        for (id in listOf("C3", "F4", "F12")) {
            val candidates = generate(out, inn, id, preferNoStem = false)
            assertTrue(candidates.isNotEmpty(), "$id should produce candidates")
            assertTrue(
                candidates.none { it.geometry == TransitionGeometry.LOOP },
                "$id is must-preserve acapella/bass craft and must not take LOOP",
            )
            assertTrue(candidates.all { it.geometry == TransitionGeometry.STRAIGHT }, "$id must stay STRAIGHT")
        }
    }

    // (b) Path A needs a silent tail; Path B needs a stem-mutable OUT vocal.
    @Test
    fun loopEligibilityPathsAreDistinct() {
        val barMs = TrackSignalOps.barDurationMs(track("x", 120.0))
        val exitMs = 4L * barMs
        val sungTail = track(
            "sung", 120.0, energy = 0.6f,
            sections = listOf(
                StructureSectionV3(0L, 100_000L, type = SectionType.CHORUS, energy = 0.6f),
                StructureSectionV3(100_000L, 200_000L, type = SectionType.OUTRO, energy = 0.6f),
            ),
        ).copy(vocalPresence50fps = List(10_000) { 0.9f })
        val f3 = recipe("F3")
        assertFalse(
            CandidateGenerator.isLoopEligible(sungTail, exitMs, f3, stemLoopAvailable = false),
            "a sung bar must not take a dry loop",
        )
        assertTrue(
            CandidateGenerator.isLoopEligible(sungTail, exitMs, f3, stemLoopAvailable = true),
            "a stem-stripped loop may mute the OUT vocal, so a clean groove bar qualifies",
        )

        val silentTail = track(
            "silent", 120.0, vocal = 0.05f, energy = 0.6f,
            sections = listOf(
                StructureSectionV3(0L, 150_000L, type = SectionType.CHORUS, energy = 0.6f),
                StructureSectionV3(150_000L, 200_000L, type = SectionType.OUTRO, energy = 0.6f),
            ),
        )
        val s2 = recipe("S2")
        assertTrue(
            CandidateGenerator.isLoopEligible(silentTail, 156_000L, s2, stemLoopAvailable = false),
            "a silent, steady-energy outro tail is a clean dry loop",
        )
    }

    // (c) Scoring: no -0.02 tax; short-outro / requiresOutLoop get +0.12, clean loop +0.04.
    @Test
    fun loopScoringRewardsShortOutroWithoutPenalisingCleanLoops() {
        val shortOut = track("short", 120.0, durationMs = 90_000L, energy = 0.6f)
        val inn = track("in", 120.0, energy = 0.6f)
        val f3 = recipe("F3")
        // Remaining runway 90_000 - 60 - 80_000 = 9_940 ms < 16 000 ms overlap.
        val loopCandidate = TransitionCandidate(
            exitMs = 80_000L, entryMs = 2_000L, swapMs = 88_000L, overlapBars = 8,
            overlapDurationMs = 16_000L, barDurationMs = 2_000L, geometry = TransitionGeometry.LOOP,
        )
        val bridgeCandidate = loopCandidate.copy(geometry = TransitionGeometry.BRIDGE)
        val req = request(shortOut, inn)
        val loop = PlacementEvaluator.scoreForDiagnostics(req, loopCandidate, f3, 0.0, 1.0)
        val bridge = PlacementEvaluator.scoreForDiagnostics(req, bridgeCandidate, f3, 0.0, 1.0)
        assertEquals(0.12, loop.components.geometryBonus, 1e-9, "short-outro loop must earn +0.12")
        assertEquals(0.03, bridge.components.geometryBonus, 1e-9)
        assertTrue(
            loop.placementScore > bridge.placementScore,
            "a short-outro LOOP must outrank the same BRIDGE",
        )

        // A long track with a clean steady loop gets the competitive +0.04, never the -0.02 tax.
        val longOut = track("long", 120.0, durationMs = 240_000L, energy = 0.6f)
        val longInn = track("longin", 120.0, energy = 0.6f)
        val clean = loopCandidate.copy(exitMs = 100_000L, swapMs = 116_000L)
        val cleanScore = PlacementEvaluator.scoreForDiagnostics(
            request(longOut, longInn), clean, f3, 0.0, 1.0,
        )
        assertEquals(0.04, cleanScore.components.geometryBonus, 1e-9, "an eligible clean loop earns +0.04")
    }

    // (d) F1 incoming-drop landing: 8 outgoing bars must map onto the detected incoming drop.
    @Test
    fun f1DropAlignedSwapLandsOnDetectedIncomingDrop() {
        val out = track(
            "oxy", 153.8461538461536, durationMs = 240_000L, energy = 0.8f,
            sections = listOf(
                StructureSectionV3(0L, 60_000L, type = SectionType.CHORUS, energy = 0.8f),
                StructureSectionV3(60_000L, 180_000L, type = SectionType.DROP, energy = 0.9f),
                StructureSectionV3(180_000L, 240_000L, type = SectionType.OUTRO, energy = 0.6f),
            ),
        )
        val inn = track(
            "burningup", 139.53488372093264, durationMs = 240_000L, energy = 0.85f,
            drops = listOf(DropEventV3(timeMs = 15_685L, strength = 0.9f)),
        )
        val f1 = recipe("F1")
        val outBarMs = TrackSignalOps.barDurationMs(out)
        val inBarMs = TrackSignalOps.barDurationMs(inn)
        val stretch = inn.bpm / TrackSignalOps.alignedFold(out.bpm, inn.bpm) / out.bpm
        // Runtime source advance is the inverse tempo ratio, not the tempo ratio itself.
        val entryMs = 15_685L - (8L * outBarMs / stretch).roundToLong()
        val exitMs = 200_000L
        val swapMs = exitMs + 8L * outBarMs
        val candidate = TransitionCandidate(
            exitMs = exitMs, entryMs = entryMs, swapMs = swapMs, overlapBars = 8,
            overlapDurationMs = 8L * outBarMs, barDurationMs = outBarMs,
            geometry = TransitionGeometry.STRAIGHT, isDropAligned = true, entryDropMs = 15_685L,
        )
        val verdict = PlacementEvaluator.evaluate(
            request(out, inn), candidate, f1, TrackSignalOps.tempoDeltaPct(out.bpm, inn.bpm), 1.0,
        )
        val accepted = verdict is PlacementVerdict.Accepted
        val dropMiss = (verdict as? PlacementVerdict.Rejected)?.detail?.contains("misses drop") == true
        assertFalse(dropMiss, "the drop must land, not miss: $verdict")
        assertTrue(accepted, "drop-aligned F1 placement should be accepted: $verdict")

        val generated = generate(out, inn, "F1").filter { it.isDropAligned }
        assertTrue(generated.isNotEmpty(), "F1 must generate drop-aligned candidates")
        assertTrue(generated.any { it.geometry == TransitionGeometry.LOOP }, "F1 must also offer LOOP")
        for (actual in generated) {
            val mappedDrop = actual.entryMs + ((actual.swapMs - actual.exitMs) / stretch).roundToLong()
            assertTrue(abs(mappedDrop - 15_685L) <= TrackSignalOps.beatDurationMs(inn) / 2L,
                "generated candidate misses the detected drop: $actual lands at $mappedDrop")
            assertEquals(actual.entryMs, TrackSignalOps.snapToDownbeat(inn, actual.entryMs, inBarMs))
        }
    }
}