package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjPhraseRole
import com.music.bitchord.djmix.core.contracts.DjPhraseSpan
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MaestroPlannerTest {
    @Test
    fun loopSelectorRequiresTrustedGridCleanPhrasesAndContinuousVocalEvidence() {
        val clean = track("clean", 120.0)
        assertNull(AutoOutroExtender.capture(clean.copy(gridConfidence = .64f), 16_000, 60_000))
        assertNull(AutoIntroTeaser.capture(clean.copy(gridConfidence = .64f), 16_000, 60_000))
        assertNull(AutoOutroExtender.capture(clean.copy(downbeatsMs = emptyList()), 16_000, 60_000))

        val crossSection = clean.copy(structure = clean.structure.copy(sections = listOf(
            StructureSectionV3(0, 17_000, type = SectionType.CHORUS, energy = .7f),
            StructureSectionV3(17_000, clean.durationMs, type = SectionType.BREAKDOWN, energy = .7f),
        )))
        assertNull(AutoOutroExtender.capture(crossSection, 16_000, 60_000))

        val noVocalEvidence = clean.copy(vocalPresence50fps = emptyList(), lyricSpans = emptyList())
        assertNull(AutoIntroTeaser.capture(noVocalEvidence, 16_000, 60_000))

        val vocalTeaser = clean.copy(vocalPresence50fps = List((clean.durationMs / 20).toInt()) { i ->
            if (i in 800..1_050) .8f else 0f
        })
        assertNull(AutoIntroTeaser.capture(vocalTeaser, 16_000, 60_000))
        assertNull(AutoOutroExtender.capture(vocalTeaser, 16_000, 24_000))
        assertNull(AutoIntroTeaser.capture(clean.copy(lyricSpans = listOf(LyricPhraseSpan(16_000, 16_500))), 16_000, 60_000))
        val drop = clean.copy(structure = clean.structure.copy(drops = listOf(DropEventV3(17_000))))
        assertNull(AutoOutroExtender.capture(drop, 16_000, 24_000))
        val brokenSeam = clean.copy(energyCurve = List(128) { if (it == 16) .4f else .8f })
        assertNull(AutoIntroTeaser.capture(brokenSeam, 16_000, 24_000))
        assertNull(AutoOutroExtender.capture(brokenSeam, 16_000, 24_000))
        val clashingSeam = clean.copy(perBeatChroma = List(clean.beatsMs.size) { beat ->
            List(12) { pitch -> if (pitch == (if (beat == 32) 0 else 6)) 1f else 0f }
        })
        assertNull(AutoOutroExtender.capture(clashingSeam, 16_000, 24_000))

        val loop = assertNotNull(AutoOutroExtender.capture(clean, 16_000, 60_000))
        assertEquals(16_000L, loop.startMs)
        assertTrue(loop.beats in setOf(4, 8, 16))
        assertTrue(AutoIntroTeaser.capture(clean, 16_000, 60_000) != null)
    }

    @Test
    fun loopReleaseIsQuantizedToWholePlaybackCycles() {
        val slice = QuantizedLoopSlice(startMs = 32_000, endMs = 40_000, beats = 16)
        val startMix = 1_375.0
        val release = 20_000.0
        val cycle = (slice.endMs - slice.startMs) / 1.1
        val quantized = assertNotNull(quantizedLoopReleaseMixMs(slice, startMix, release, 1.1))
        val cycles = (quantized - startMix) / cycle
        assertEquals(cycles.roundToLong().toDouble(), cycles, 1e-9)
        assertTrue(quantized <= release)
        assertTrue(release - quantized < cycle)
        assertNull(quantizedLoopReleaseMixMs(slice, 18_000.0, 20_000.0, 1.0))
    }

    @Test
    fun metricModulationUsesExactPulseRatiosAndInverseRatePhysics() {
        val cases = listOf(
            Triple(86.0, 126.0, 1.5) to (2f / 3f),
            Triple(132.0, 100.0, .75) to (4f / 3f),
            Triple(100.0, 132.0, 4.0 / 3.0) to .75f,
            Triple(126.0, 86.0, 2.0 / 3.0) to 1.5f,
        )
        for ((inputs, echoBeats) in cases) {
            val (out, incoming, ratio) = inputs
            val move = assertNotNull(TempoBridgePlanner.ratioBridge(out, incoming))
            assertEquals(echoBeats, move.echoBeats, 1e-6f)
            assertEquals((incoming / out) / ratio, move.outgoingRate, 1e-9)
            assertFalse(move.beatMatched)
            val request = PlannerRequest(1, track("from", out), track("to", incoming),
                djLevel = DjLevel.FESTIVAL, positionMs = 20_000, preferNoStemVariant = true)
            // The bridge stays a legal, fully built candidate in the admitted pool;
            // whether it wins (or makes a top-3 portfolio) is ranking's call.
            val pool = ClubEnginePlanner.candidatePool(request, BuiltInRecipeCatalog.entries)
            val bridge = assertNotNull(MaestroJointRanker.scored(pool.request, pool.candidates)
                .mapNotNull { (plan, _) -> plan.choreography }
                .firstOrNull { it.technique == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE })
            assertEquals(echoBeats, bridge.echoBeats, 1e-6f)
        }
        val octave = assertNotNull(TempoBridgePlanner.ratioBridge(70.0, 140.0))
        assertEquals(1f, octave.echoBeats)
        assertTrue(octave.beatMatched)

        val weakGrid = PlannerRequest(1, track("weak", 86.0).copy(gridConfidence = .64f), track("fast", 126.0),
            djLevel = DjLevel.CLUB, positionMs = 20_000)
        assertTrue(TempoBridgePlanner.candidates(weakGrid).none {
            it.technique == DjTechnique.POLYRHYTHMIC_ECHO_LOCK ||
                it.technique == DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE
        })
    }

    @Test
    fun allPlannerEntrypointsUseTheSameGuardedMovePool() {
        val out = track("organic-out", 120.0)
        val incoming = track("organic-in", 120.0).copy(keyCamelot = "3B")
        val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.SUBTLE,
            positionMs = 20_000, preferNoStemVariant = true)
        val catalog = BuiltInRecipeCatalog.entries
        val native = assertNotNull(ClubEnginePlanner.portfolio(request, catalog, 1, includeSubtle = true).winner)
        val combined = PairPlanner.planPortfolio(request, catalog, maxCandidates = 1)
        assertEquals(native, assertNotNull(combined.winner, combined.refusalDetail))
        assertTrue(native.recipeId !in setOf("S4", "S5"))
    }

    @Test
    fun expressivePortfolioUsesHistoryAndKeepsNoStemMovesDry() {
        val clean = PlannerRequest(1, track("variety-out", 120.0), track("variety-in", 120.0),
            djLevel = DjLevel.FESTIVAL, positionMs = 20_000, preferNoStemVariant = true)
        val first = assertNotNull(PairPlanner.planPortfolio(clean).candidates.mapNotNull { it.choreography }
            .firstOrNull { it.technique != DjTechnique.PHRASE_BLEND })
        val rotated = PairPlanner.planPortfolio(clean.copy(recentTechniques = listOf(first.technique)))
        assertNotNull(rotated.winner)
        assertTrue(rotated.winner?.choreography?.technique?.signatureMove != first.technique.signatureMove)

        val sung = track("sung", 120.0).copy(
            vocalPresence50fps = List(128_000 / 20) { .8f },
            lyricSpans = listOf(LyricPhraseSpan(32_000, 40_000)),
            phraseSpans = listOf(DjPhraseSpan(32_000, 48_000, 16, 24, DjPhraseRole.VERSE_VOCAL)),
        )
        val noStem = PlannerRequest(2, sung, track("no-stem-in", 120.0), djLevel = DjLevel.FESTIVAL,
            positionMs = 20_000, preferNoStemVariant = true)
        val portfolio = PairPlanner.planPortfolio(noStem)
        assertNotNull(portfolio.winner, portfolio.refusalDetail)
        assertTrue(portfolio.candidates.none { it.choreography?.technique in setOf(
            DjTechnique.ACAPELLA_RIDE, DjTechnique.STEM_MASHUP_VOCAL_OVER,
        ) })
        assertTrue(portfolio.candidates.none { it.recipeId in setOf("C3", "F4") })
        assertTrue(portfolio.candidates.all { it.requiredStems.isEmpty() })
    }

    @Test
    fun clubEngineAlignsOutgoingAndIncomingCuesToPhraseAnchorBarAndSnappedPhrases() {
        val baseOut = track("anchor-out", 120.0)
        val baseIn = track("anchor-in", 120.0)
        val anchoredOut = baseOut.copy(
            structure = baseOut.structure.copy(phraseLenBars = 8, phraseAnchorBar = 3, phrases = emptyList()),
        )
        val anchoredIn = baseIn.copy(
            structure = baseIn.structure.copy(phraseLenBars = 8, phraseAnchorBar = 3, phrases = emptyList()),
        )
        val anchoredReq = PlannerRequest(
            1, anchoredOut, anchoredIn,
            djLevel = DjLevel.CLUB, positionMs = 20_000, preferNoStemVariant = true,
        )
        val portfolio = assertNotNull(
            ClubEnginePlanner.portfolio(anchoredReq, BuiltInRecipeCatalog.entries, limit = 5, includeSubtle = true),
        )
        val winner = assertNotNull(portfolio.winner, portfolio.refusalDetail)
        val exitBar = ((winner.frozenExitMs + ((winner.choreography?.approachSeconds ?: 0.0) * 1000.0).roundToLong()) / 2_000.0).roundToLong()
        val entryBar = (winner.frozenEntryMs / 2_000.0).roundToLong()
        assertEquals(3L, exitBar % 8L, "Expected outgoing phrase exit bar % 8 == 3, got bar $exitBar (exitMs=${winner.frozenExitMs})")
        assertEquals(3L, entryBar % 8L, "Expected incoming phrase entry bar % 8 == 3, got bar $entryBar (entryMs=${winner.frozenEntryMs})")

        val unsnappedOut = baseOut.copy(
            structure = baseOut.structure.copy(
                phraseLenBars = 8,
                phraseAnchorBar = 0,
                phrases = listOf(PhraseBoundaryV3(104_060L, 52)),
            ),
        )
        val unsnappedReq = PlannerRequest(
            2, unsnappedOut, baseIn,
            djLevel = DjLevel.CLUB, positionMs = 20_000, preferNoStemVariant = true,
        )
        val snappedWinner = assertNotNull(
            ClubEnginePlanner.portfolio(unsnappedReq, BuiltInRecipeCatalog.entries, limit = 5, includeSubtle = true)?.winner,
        )
        assertTrue(snappedWinner.frozenExitMs in baseOut.downbeatsMs, "Expected snapped exit downbeat, got ${snappedWinner.frozenExitMs}")
    }

    @Test
    fun legacyCandidateInjectionCannotOverrideNeutralVariety() {
        val baseReq = PlannerRequest(
            1, track("var-out", 120.0), track("var-in", 120.0),
            djLevel = DjLevel.CLUB, positionMs = 20_000, preferNoStemVariant = true,
        )
        val base = assertNotNull(PairPlanner.planPortfolio(baseReq, maxCandidates = 1).winner)
        val choreography = assertNotNull(base.choreography)
        val recentReq = baseReq.copy(recentTechniques = listOf(DjTechnique.LR4_BASS_SWAP))
        val weakFresh = base.copy(
            recipeId = "C5",
            tasteAdjustment = 0.0,
            choreography = choreography.copy(technique = DjTechnique.LOOP_EXTEND_RIDE),
        )
        val closeRecent = base.copy(
            recipeId = "S2",
            tasteAdjustment = 0.03,
            choreography = choreography.copy(technique = DjTechnique.LR4_BASS_SWAP),
        )
        val closeRanked = MaestroJointRanker.rank(recentReq, listOf(closeRecent, weakFresh), limit = 3)
        assertEquals(DjTechnique.LOOP_EXTEND_RIDE, closeRanked.firstOrNull()?.choreography?.technique)

        val strongRecent = base.copy(
            recipeId = "S2",
            tasteAdjustment = 0.25,
            choreography = choreography.copy(technique = DjTechnique.LR4_BASS_SWAP),
        )
        val strongRanked = MaestroJointRanker.rank(recentReq, listOf(strongRecent, weakFresh), limit = 3)
        assertEquals(DjTechnique.LOOP_EXTEND_RIDE, strongRanked.firstOrNull()?.choreography?.technique)
        assertTrue(strongRanked.all { it.tasteAdjustment == 0.0 })
    }

    private fun track(id: String, bpm: Double): TrackAnalysisV3 {
        val duration = 128_000L
        val beatMs = 60_000.0 / bpm
        val beats = (0 until (duration / beatMs).toInt()).map { (it * beatMs).roundToLong() }
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        return TrackAnalysisV3(
            trackId = id, durationMs = duration, analysisLevel = AnalysisLevel.FULL, bpm = bpm,
            gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats,
            vocalPresence50fps = List((duration / 20).toInt()) { 0f },
            energyCurve = List(128) { .7f },
            structure = SongStructureV3(
                sections = listOf(StructureSectionV3(0, duration, type = SectionType.INSTRUMENTAL, energy = .7f, loopable = true)),
                phrases = downbeats.filterIndexed { index, _ -> index % 8 == 0 }
                    .mapIndexed { index, ms -> PhraseBoundaryV3(ms, index * 8) },
            ),
            keyCamelot = "8A", keyConfidence = .9f,
        )
    }
}
