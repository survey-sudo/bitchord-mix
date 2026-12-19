package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.BlendTempoClock
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DeckRenderSetupV1
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.RenderGeometryV1
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MusicalEventAlignmentTest {
    @Test fun sharedClockPlacementLandsBothAnalyzedStrikesWithoutSoloGlideOrSettle() {
        for ((a, b) in listOf(124.0 to 128.0, 120.0 to 126.0)) {
            fun exactTrack(id: String, bpm: Double): TrackAnalysisV3 {
                val base = track(id, 500)
                val beats = (0..500).map { (it * 60_000.0 / bpm).toLong() }.takeWhile { it < base.durationMs }
                return base.copy(bpm = bpm, beatsMs = beats,
                    downbeatsMs = beats.filterIndexed { index, _ -> index % 4 == 0 },
                    structure = base.structure.copy(drops = listOf(DropEventV3(beats[32])),
                        phrases = beats.mapIndexedNotNull { index, at ->
                            if (index % 32 == 0) PhraseBoundaryV3(at, index / 4) else null
                        }))
            }
            val out = exactTrack("out", a)
            val incoming = exactTrack("in", b)
            val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 120_000,
                preferNoStemVariant = true)
            val plans = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
                .filter { BlendTempoClock.from(it) != null }
            assertTrue(plans.isNotEmpty(), "$a -> $b")
            for (plan in plans) {
                val move = assertNotNull(plan.choreography)
                val clock = assertNotNull(BlendTempoClock.from(plan))
                assertEquals(0.0, move.approachSeconds)
                assertEquals(0.0, move.tempoGlide?.settleSeconds)
                val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
                val aAt = plan.outgoingAt(strike)
                val bAt = plan.incomingAt(strike)
                assertTrue(out.beatsMs.any { abs(it - aAt) <= 2 }, "OUT $aAt: $plan")
                assertTrue(incoming.beatsMs.any { abs(it - bAt) <= 2 }, "IN $bAt: $plan")
                assertTrue(abs(plan.recipeParams.getValue(MusicalEventAlignment.OUT_SOURCE_MS) - aAt) <= 2)
                assertTrue(abs(plan.recipeParams.getValue(MusicalEventAlignment.IN_SOURCE_MS) - bAt) <= 2)
                assertEquals(1.0, clock.rate(DeckTarget.OUT, clock.holdSeconds))
                assertEquals(1.0, clock.rate(DeckTarget.IN, clock.releaseSeconds))
            }
            val first = plans.first()
            val pivot = assertNotNull(ClubEnginePlanner.pivot(request, first, assertNotNull(first.choreography).technique))
            val pivotClock = assertNotNull(BlendTempoClock.from(pivot))
            assertEquals(b / a, pivotClock.outgoingEndRate, 1e-9, "re-placement must not square the gap")
        }
    }

    @Test
    fun filterPointsARoundingErrorApartStayOneMoment() {
        val move = com.music.bitchord.djmix.core.contracts.Vc108Choreography(DjTechnique.DUB_ECHO_FREEZE,
            nativeDrop = true, harmonicWash = true)
        val plan = com.music.bitchord.djmix.core.contracts.TransitionPlanV1(planId = "freeze", generation = 1,
            outTrackId = "out", inTrackId = "in", djLevel = DjLevel.CLUB,
            geometry = com.music.bitchord.djmix.core.contracts.TransitionGeometry.STRAIGHT, frozenExitMs = 101_825,
            frozenEntryMs = 1_060, swapDownbeatMs = 113_265, overlapDurationMs = 14_300, barDurationMs = 2_860,
            recipeId = "C2", recipeName = "Echo freeze", choreography = move,
            recipeParams = mapOf("clubEngine" to 1.0, "incomingHoldSec" to 11.44))
        val times = assertNotNull(com.music.bitchord.djmix.core.recipes.ClubEngineCurves(plan, move)
            .filterLane(com.music.bitchord.djmix.core.contracts.DeckTarget.OUT)).timesSec
        assertTrue(times.zipWithNext().all { (a, b) -> b > a }, "$times")
    }

    @Test
    fun loopingDeckIsNeverHeldToABeatItCannotReach() {
        val out = track("out", 500)
        val incoming = track("in", 500)
        val straight = ClubEnginePlanner.generateCandidates(PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB,
            positionMs = 120_000, preferNoStemVariant = true), BuiltInRecipeCatalog.entries).candidates
            .first { it.choreography?.technique == DjTechnique.PHRASE_BLEND && it.choreography?.outgoingLoopStartSec == null }
        val strike = (straight.swapDownbeatMs - straight.frozenExitMs).toDouble()
        val strikeSource = straight.outgoingRhythmAt(strike)
        // Every analyzed beat sits 25 ms late, the wobble real beat trackers show around a steady tempo.
        val wobbly = out.copy(beatsMs = out.beatsMs.map { it + 25 })
        fun event(plan: com.music.bitchord.djmix.core.contracts.TransitionPlanV1) =
            MusicalEventAlignment.freeze(plan, wobbly, incoming).recipeParams.getValue(MusicalEventAlignment.OUT_SOURCE_MS)
        assertEquals(strikeSource + 25.0, event(straight), "the build bends a straight deck onto its beat")
        // A holds a loop that begins after the strike, so the strike itself stays where the clock puts it.
        val looping = straight.copy(choreography = straight.choreography!!.copy(
            outgoingLoopStartSec = (strikeSource + 2_000) / 1000.0, outgoingLoopEndSec = (strikeSource + 4_000) / 1000.0,
            outgoingLoopReleaseMixSec = straight.overlapDurationMs / 1000.0))
        assertEquals(strikeSource.toDouble(), event(looping), "a looping deck is only checked, never bent")
    }

    @Test
    fun nativeAndMatchedArrivalsMapTheActualStrikeOntoOutgoingMusicalEndpoints() {
        for ((outBeat, inBeat) in listOf(650L to 555L, 500L to 500L, 500L to 490L,
            500L to 1000L, 500L to 250L)) {
            val out = track("out", outBeat)
            val incoming = track("in", inBeat)
            val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.FESTIVAL, positionMs = 120_000,
                preferNoStemVariant = true)
            val plans = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
                .filter { it.choreography?.technique == DjTechnique.DROP_SWAP }
            assertTrue(plans.isNotEmpty(), "$outBeat -> $inBeat must retain an earned arrival")
            for (plan in plans) {
                val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
                val actualOut = plan.outgoingRhythmAt(strike)
                val actualIn = plan.incomingAt(strike)
                assertTrue(out.downbeatsMs.any { abs(it - actualOut) <= 2 }, "OUT event $actualOut, $outBeat -> $inBeat")
                assertTrue(incoming.downbeatsMs.any { abs(it - actualIn) <= 2 }, "IN event $actualIn, $outBeat -> $inBeat")
                assertTrue(TrackSignalOps.musicalArrivals(incoming).any { abs(it - actualIn) <= 2 })
                if (plan.choreography?.blendTempoClock != null) {
                    assertTrue(abs(actualOut - plan.recipeParams.getValue(MusicalEventAlignment.OUT_SOURCE_MS)) <= 2)
                    assertTrue(abs(actualIn - plan.recipeParams.getValue(MusicalEventAlignment.IN_SOURCE_MS)) <= 2)
                } else {
                    assertEquals(actualOut.toDouble(), plan.recipeParams[MusicalEventAlignment.OUT_SOURCE_MS])
                    assertEquals(actualIn.toDouble(), plan.recipeParams[MusicalEventAlignment.IN_SOURCE_MS])
                }
                // A landing preserves B's own subsequent bar phase at its rate;
                // neither its cue nor its source clock rewinds after the swap.
                val move = assertNotNull(plan.choreography)
                val rate = move.incomingRate
                for (bar in 1..4) {
                    val source = plan.incomingAt(strike + bar * 4 * inBeat / rate)
                    // Tempo settle is intentionally a rate integral. Native
                    // arrivals have no settle and preserve these exact bars.
                    if (move.nativeDrop) assertEquals(actualIn + bar * 4 * inBeat, source)
                }
            }
        }
    }

    @Test
    fun loudPickupDoesNotReplaceTheAnalyzedBarButExplicitPickupPhraseSurvives() {
        val base = track("in", 548).copy(durationMs = 60_000,
            beatsMs = (0..110).map { 242L + it * 548L },
            downbeatsMs = (0..110).filter { it % 4 == 2 }.map { 242L + it * 548L },
            energyCurve = List(600) { if (it * 100 < 27_094) .2f else .8f },
            structure = SongStructureV3(drops = listOf(DropEventV3(27_000))))
        // The energetic beat is 27.094; bar one is the following 27.642.
        val downbeat = 27_642L
        assertEquals(listOf(downbeat), TrackSignalOps.musicalArrivals(base))
        val pickup = base.copy(structure = base.structure.copy(phrases = listOf(PhraseBoundaryV3(27_094))))
        assertTrue(27_094L in TrackSignalOps.musicalArrivals(pickup))
    }

    @Test
    fun measuredBassAttackPinsBeatOneWhenShortEnergyReadBorrowsNextBin() {
        val beats = (0..60).map { 1_100L + it * 600 }
        val downbeat = beats[12]
        val beatTwo = beats[13]
        val bass = List(beats.size) { if (it == 12) -10f else if (it == 13) -15f else -32f }
        val incoming = track("in", 600).copy(durationMs = 48_000, beatsMs = beats,
            downbeatsMs = beats.filterIndexed { index, _ -> index % 4 == 0 },
            energyCurve = List(48) { if (it < 9) .55f else .90f },
            perBeatSubBassRmsDb = bass, structure = SongStructureV3())

        // The 150 ms beat-two window reaches the next 1 s bin; beat one's window doesn't.
        assertEquals(downbeat, TrackSignalOps.musicalArrivalAt(incoming, downbeat))
        assertEquals(beatTwo, TrackSignalOps.musicalArrivalAt(incoming.copy(perBeatSubBassRmsDb = emptyList()), downbeat))
        val strongerLater = bass.toMutableList().apply { this[13] = -9f }
        assertEquals(beatTwo, TrackSignalOps.musicalArrivalAt(incoming.copy(perBeatSubBassRmsDb = strongerLater), downbeat))
    }

    @Test
    fun finalGeometryChecksNativeEventIdentityIncludingLoopsAndSourceNudges() {
        val request = PlannerRequest(1, track("out", 650), track("in", 555), djLevel = DjLevel.FESTIVAL,
            positionMs = 120_000, preferNoStemVariant = true)
        val plan = assertNotNull(ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .firstOrNull { it.choreography?.technique == DjTechnique.DROP_SWAP })
        val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
        val outSource = plan.recipeParams.getValue(MusicalEventAlignment.OUT_SOURCE_MS)
        val inSource = plan.recipeParams.getValue(MusicalEventAlignment.IN_SOURCE_MS)
        fun deck(source: Double) = DeckRenderSetupV1(0.0, 20_000_000, 0, 0, null,
            listOf(0.0, strike, strike + 4000), listOf(source - strike, source, source + 4000),
            true, (strike + 4000) / 1000, 0.0, 1f, null)
        val geometry = RenderGeometryV1(deck(outSource), deck(inSource), (strike + 4000) / 1000,
            (inSource + 4000) / 1000, strike / 1000, inSource / 1000, true)
        assertTrue(MusicalEventAlignment.evaluate(plan, geometry, 1000).aligned)
        val shifted = geometry.copy(inbound = geometry.inbound.copy(
            knotPositions = geometry.inbound.knotPositions.map { it + 35 }))
        assertFalse(MusicalEventAlignment.evaluate(plan, shifted, 1000).aligned,
            "nativeDrop is not exempt from source-event identity")
        // An unwrapped source of 10s released at 10s reads the captured END
        // at 4s; at the next 500ms it reads 4.5s, never the captured START.
        val loop = deck(10_000.0).copy(loopStartFrame = 2000, loopEndFrame = 4000, releaseAtFrame = 10_000.0)
        assertEquals(4_000.0, MusicalEventAlignment.sourceAt(loop, strike, 1000))
        assertEquals(4_500.0, MusicalEventAlignment.sourceAt(loop, strike + 500, 1000))
    }

    private fun track(id: String, beatMs: Long): TrackAnalysisV3 {
        val beats = (0L..240_000L step beatMs).toList()
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        val drop = 32 * beatMs
        return TrackAnalysisV3(trackId = id, durationMs = 240_000, bpm = 60_000.0 / beatMs,
            gridConfidence = .95f, analysisLevel = AnalysisLevel.FULL, beatsMs = beats, downbeatsMs = downbeats,
            keyCamelot = "8A", keyConfidence = .95f, energyCurve = List(240) { .75f },
            vocalPresence50fps = List(12_000) { 0f }, perBeatSubBassRmsDb = List(beats.size) { -24f },
            structure = SongStructureV3(sections = listOf(StructureSectionV3(0, 240_000,
                type = SectionType.INSTRUMENTAL, energy = .75f)), drops = listOf(DropEventV3(drop)),
                phrases = beats.mapIndexedNotNull { index, at ->
                    if (index % 32 == 0) PhraseBoundaryV3(at, index / 4) else null
                }))
    }
}
