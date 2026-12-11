package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.test.*

class R9SeamSearchTest {
    private fun track(id: String, bpm: Double, incoming: Boolean = false): TrackAnalysisV3 {
        val beat = (60_000 / bpm).toLong()
        val bars = (0L..180_000L step 4 * beat).toList()
        return TrackAnalysisV3(trackId = id, durationMs = 180_000, analysisLevel = AnalysisLevel.FULL,
            bpm = bpm, gridConfidence = .95f, beatsMs = (0L..180_000L step beat).toList(), downbeatsMs = bars,
            energyCurve = List(180) { if (incoming && it < 20) .25f else .8f },
            vocalPresence50fps = List(9_000) { if (!incoming && it * 20L in 145_000L..151_000L) .8f else 0f },
            lyricSpans = if (incoming) emptyList() else listOf(LyricPhraseSpan(145_000, 151_000)),
            structure = SongStructureV3(sections = listOf(
                StructureSectionV3(0, 20_000, type = SectionType.INTRO, confidence = .8f, onsetRate = .5f),
                StructureSectionV3(20_000, 180_000, type = SectionType.VERSE, confidence = .8f, onsetRate = 3f)),
                phrases = bars.filterIndexed { i, _ -> i % 4 == 0 }.map { PhraseBoundaryV3(it, confidence = .8f) }))
    }
    private fun request() = PlannerRequest(1, track("out", 120.0), track("in", 151.0, true),
        djLevel = DjLevel.CLUB, mixEnergy = 66, positionMs = 30_000, preferNoStemVariant = true)

    @Test fun absentOrFalseFlagKeepsTheSameSerializedPlanning() {
        val json = Json { encodeDefaults = false }
        val r = request()
        val absent = json.decodeFromString<PlannerRequest>(json.encodeToString(PlannerRequest.serializer(), r))
        assertFalse(absent.r9SeamSearch)
        val before = json.encodeToString(TransitionPortfolio.serializer(), PairPlanner.planPortfolio(absent))
        val after = json.encodeToString(TransitionPortfolio.serializer(), PairPlanner.planPortfolio(r.copy(r9SeamSearch = false)))
        assertEquals(before, after)
        assertFalse(before.contains("ROLE_HANDOFF"))
        assertFalse(before.contains("seamFit"))
    }

    @Test fun roleHandoffPreservesTheLineAndDecodeAndNativePitchBudgets() {
        val r = request().copy(r9SeamSearch = true,
            outDecodeRangeMs = TimeRangeMs(144_000, 178_000), inDecodeRangeMs = TimeRangeMs(0, 80_000))
        val seam = R9SeamSearch(r)
        // An unlike pulse has free clocks; a related one may lock within the same safety budget.
        for (incomingBpm in listOf(151.0, 124.0, 180.0)) {
            val input = r.copy(inTrack = track("in", incomingBpm, true))
            val search = R9SeamSearch(input)
            val plans = search.roleHandoffs(listOf(146_000, 148_000), BuiltInRecipeCatalog.byId("S5"))
            assertTrue(plans.isNotEmpty())
            for (p in plans) {
                val m = assertNotNull(p.choreography)
                val end = assertNotNull(m.outgoingCodaEndMs)
                assertTrue(end in 1 until p.overlapDurationMs)
                assertEquals(151_000L, p.frozenExitMs + end)
                assertTrue(p.frozenExitMs >= r.outDecodeRangeMs!!.startMs)
                assertTrue(p.frozenExitMs + p.overlapDurationMs + 550 <= r.outDecodeRangeMs!!.endMs)
                assertTrue(p.frozenEntryMs >= r.inDecodeRangeMs!!.startMs)
                assertTrue(p.incomingAt(p.overlapDurationMs.toDouble()) + 550 < r.inDecodeRangeMs!!.endMs)
                assertTrue(p.swapDownbeatMs > p.frozenExitMs && p.swapDownbeatMs < p.frozenExitMs + p.overlapDurationMs)
                assertTrue(search.evidenced(p.frozenEntryMs))
                assertTrue(abs(p.outgoingPitchSemitones) <= 1 && abs(p.incomingPitchSemitones) <= 1)
                assertEquals(1.0, m.outgoingRate)
                assertTrue(abs(m.incomingRate - 1) <= .08)
                if (incomingBpm == 151.0) { assertFalse(m.beatMatched); assertEquals(DeckTarget.IN, m.sparseBridgeDeck) }
                val curves = ClubEngineCurves(p, m)
                for (deck in DeckTarget.entries) {
                    val lanes = listOfNotNull(curves.fader(deck), curves.filterLane(deck))
                    for (lane in lanes) assertTrue(lane.timesSec.all { it >= 0 && it <= curves.tailEnd })
                    for (lane in curves.rackLanes(deck)) assertTrue(lane.timesSec.all { it >= 0 && it <= curves.release })
                }
                val echo = curves.landingSend(EnvelopeKind.ECHO_SEND)
                assertTrue(echo.timesSec.zip(echo.values).none { (time, value) -> time < end / 1000.0 && value > 0 })
            }
        }
        assertTrue(seam.roleHandoffs(listOf(146_000), BuiltInRecipeCatalog.byId("S5")).isNotEmpty())
        val truncated = r.copy(outDecodeRangeMs = TimeRangeMs(144_000, 149_000))
        assertTrue(R9SeamSearch(truncated).roleHandoffs(listOf(146_000), BuiltInRecipeCatalog.byId("S5")).isEmpty())
    }
}
