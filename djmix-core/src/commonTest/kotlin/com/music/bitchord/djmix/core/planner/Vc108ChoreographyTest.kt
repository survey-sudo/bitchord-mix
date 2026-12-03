package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjArchetypeFamily
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Vc108ChoreographyTest {
    private fun track(id: String, bpm: Double, bass: Float = -18f, key: String = "8A"): TrackAnalysisV3 {
        val beats = List((128_000 * bpm / 60_000).toInt()) { (it * 60_000.0 / bpm).roundToLong() }
        return TrackAnalysisV3(
            trackId = id, durationMs = 128_000, bpm = bpm, gridConfidence = .95f, analysisLevel = AnalysisLevel.FULL,
            beatsMs = beats, downbeatsMs = beats.filterIndexed { index, _ -> index % 4 == 0 },
            structure = SongStructureV3(phrases = beats.mapIndexedNotNull { index, ms ->
                PhraseBoundaryV3(ms, index / 4).takeIf { index % 32 == 0 }
            }),
            perBeatSubBassRmsDb = List(beats.size) { bass }, keyCamelot = key, keyConfidence = .95f,
        )
    }

    private fun request(level: DjLevel, out: TrackAnalysisV3, inn: TrackAnalysisV3) =
        PlannerRequest(1, out, inn, djLevel = level, positionMs = 60_000, preferNoStemVariant = true)

    @Test
    fun asymmetricThreeToTwoLockKeepsIncomingNativeAcrossTiers() {
        val out = track("out", 86.0, key = "E major")
        val inn = track("in", 126.0, key = "C# major")
        for (level in DjLevel.entries) for (dry in listOf(false, true)) {
            val request = request(level, out, inn).copy(preferNoStemVariant = dry)
            val choice = assertNotNull(PairPlanner.planPortfolio(request).winner)
            val move = assertNotNull(choice.choreography)
            assertEquals(DjArchetypeFamily.TEMPO_BRIDGE, move.family)
            assertTrue(assertNotNull(choice.acousticVerification).passed)
            if (level != DjLevel.SUBTLE) {
                assertEquals(DjTechnique.POLYRHYTHMIC_ECHO_LOCK, move.technique)
                assertEquals(84.0, 86.0 * move.outgoingRate, .001)
                assertEquals(.75f, move.echoBeats)
                assertEquals(126.0, request.inTrack.bpm)
            } else {
                assertEquals(DjTechnique.DUB_ECHO_FREEZE, move.technique)
            }
        }
    }

    @Test
    fun bassSwapNeedsTwoComparableBasslines() {
        val out = track("out", 120.0)
        val plan = assertNotNull(PairPlanner.planPortfolio(request(DjLevel.CLUB, out, track("in", 120.0))).winner)
        fun swaps(db: Float) = ArchetypeChoreographer.shouldSwapBass(
            request(DjLevel.CLUB, out, track("in", 120.0, db)), plan,
        )
        assertTrue(swaps(-29f))
        assertFalse(swaps(-36f))
    }

    @Test
    fun festivalPortfolioUsesCreativeMovesAndKeepsAlternativesDistinct() {
        val out = track("out", 124.0)
        val inn = track("in", 125.0)
        val quietEnd = setOf(DjArchetypeFamily.VELVET_ORGANIC_FLOW, DjArchetypeFamily.CLEAN_PHRASE_HANDOVER)
        val pairGenres = listOf("DANCE" to "POP", "POP" to "HIPHOP", "HIPHOP" to "DANCE", "DANCE" to "DANCE")
        val winners = pairGenres.map { (from, to) ->
            val input = request(DjLevel.FESTIVAL, out, inn).copy(outGenus = from, inGenus = to)
            val portfolio = PairPlanner.planPortfolio(input)
            assertTrue(portfolio.candidates.size in 2..3)
            assertEquals(portfolio.candidates.size, portfolio.candidates.map {
                Triple(it.choreography?.technique, it.frozenExitMs, it.frozenEntryMs)
            }.distinct().size)
            assertTrue(portfolio.candidates.all { it.acousticVerification?.passed == true })
            assertNotNull(portfolio.winner)
        }
        assertTrue(winners.count { it.choreography?.family !in quietEnd }.toDouble() / winners.size >= .90)
        val subtle = request(DjLevel.SUBTLE, out.copy(minSafeExitMs = 88_000), inn.copy(recommendedCueInMs = 1_000))
            .copy(outGenus = "BALLAD", inGenus = "RNB")
        val winner = assertNotNull(PairPlanner.planPortfolio(subtle).winner)
        assertTrue(winner.frozenExitMs >= 88_000 && winner.frozenEntryMs >= 1_000)
        assertTrue(winner.choreography?.hardVocalCut == false)
        assertTrue(winner.choreography?.family in quietEnd)
    }

    @Test
    fun upcomingAmbientTrackReservesTheDropAndFestivalDoesNotRepeatTheSameMove() {
        val out = track("out", 120.0)
        val inn = track("in", 120.0)
        val festival = request(DjLevel.FESTIVAL, out, inn)
        val fresh = assertNotNull(PairPlanner.planPortfolio(festival).winner)
        val next = assertNotNull(PairPlanner.planPortfolio(festival.copy(recentRecipeIds = listOf(
            assertNotNull(fresh.choreography).technique.name), upcomingTracks = listOf(
            UpcomingTrackSummary("ambient", 72.0, .10f, "AMBIENT"),
            UpcomingTrackSummary("ambient-2", 96.0, .20f, "AMBIENT"),
            UpcomingTrackSummary("return", 126.0, .85f, "DANCE"),
        ))).winner)
        assertTrue(next.choreography?.technique != fresh.choreography?.technique)
        assertTrue(next.choreography?.family != DjArchetypeFamily.FESTIVAL_PEAK_DROP)
    }

    @Test
    fun verifierDetectsEachGateAndBoundsRepairs() {
        val out = track("out", 120.0).copy(lyricSpans = listOf(LyricPhraseSpan(62_500, 63_500)))
        val input = request(DjLevel.CLUB, out, track("in", 120.0))
        val plan = assertNotNull(PairPlanner.planPortfolio(input).winner).let { base ->
            base.copy(frozenExitMs = 60_000, overlapDurationMs = 3_000, swapDownbeatMs = 62_000,
                choreography = assertNotNull(base.choreography).copy(beatMatched = true, hardVocalCut = true,
                    outgoingVocalMuteMs = null, vocalFinishOffsetMs = null))
        }
        val windows = List(30) { index ->
            AcousticProbeWindow(index * 100L, 100, .3, .3, .3, .3, .2, .2, .5, .5, -23.0, -1.0,
                summedSubBassRms = .39, kickLagMs = 42.0, harmonicRoughness = .92)
        }
        val provider = AcousticProbeProvider { _, _ -> AcousticProbe(1_000, windows) }
        val failed = AcousticMixVerifier.verify(input, plan, provider)
        assertEquals(AcousticGate.entries.toSet(), failed.gates.filterValues { !it }.keys)
        val attempted = AcousticMixVerifier.verifyWithRepair(input, plan, provider)
        assertFalse(attempted.acousticVerification?.passed == true)
        assertEquals(2, attempted.acousticVerification?.repairPasses)
    }

    @Test
    fun portfolioReprobesAndUsesCleanHandoverWhenRenderedCreativeMovesStillClash() {
        val input = request(DjLevel.FESTIVAL, track("out", 120.0), track("in", 120.0))
        val provider = AcousticProbeProvider { request, plan ->
            val probe = EnvelopeAcousticProbeProvider.probe(request, plan)
            if (plan.choreography?.technique == DjTechnique.BREATH_CROSSFADE) probe else probe.copy(windows =
                probe.windows.map { window ->
                    if (window.startFrame in 0 until plan.overlapDurationMs) {
                        window.copy(outgoingVocalRms = .5, incomingVocalRms = .5, summedLufs = 0.0)
                    } else window
                })
        }
        val portfolio = PairPlanner.planPortfolio(input.copy(acousticProbeProvider = provider))
        val winner = assertNotNull(portfolio.winner)
        assertEquals(DjTechnique.BREATH_CROSSFADE, winner.choreography?.technique)
        assertTrue(assertNotNull(winner.acousticVerification).passed)
    }
}
