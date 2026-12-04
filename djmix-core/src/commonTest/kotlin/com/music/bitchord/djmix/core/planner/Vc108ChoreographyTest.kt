package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjArchetypeFamily
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjPhraseRole
import com.music.bitchord.djmix.core.contracts.DjPhraseSpan
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.LyricPhraseSpan
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.random.Random
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Vc108ChoreographyTest {
    @Test
    fun festivalAdaptsToASixteenBeatExitRunwayWithoutRelaxingMinimumExit() {
        val out = track("short", 120.0).copy(durationMs = 34_000, minSafeExitMs = 24_000,
            beatsMs = (0L..34_000 step 500).toList(), downbeatsMs = (0L..34_000 step 2_000).toList(),
            structure = SongStructureV3())
        val req = request(DjLevel.FESTIVAL, out, track("in", 120.0)).copy(positionMs = 0,
            deferAcousticVerification = true)
        val winner = assertNotNull(PairPlanner.planPortfolio(req).winner)
        assertTrue(winner.frozenExitMs >= 24_000)
        assertTrue(winner.overlapDurationMs in 8_000..14_000)
        assertTrue(winner.frozenExitMs + winner.overlapDurationMs <= 33_450)
        assertTrue(winner.choreography!!.technique.festivalRecipeId != null)
    }

    @Test
    fun tempoApproachUsesTheSameClockAsFrozenIncomingHold() {
        val pair = request(DjLevel.CLUB, track("out", 151.8987341772167), track("in", 72.63922518159865))
            .copy(deferAcousticVerification = true)
        val plan = assertNotNull(PairPlanner.planPortfolio(pair).winner)
        assertEquals(plan.recipeParams.getValue("incomingHoldSec"), plan.choreography!!.approachSeconds)
    }

    @Test
    fun incomingVocalCueSearchContinuesPastBlockedFirstDownbeat() {
        val incoming = track("in", 120.0).copy(vocalPresence50fps = List(6_400) { if (it < 100) .9f else 0f })
        val req = request(DjLevel.FESTIVAL, track("out", 120.0), incoming).copy(deferAcousticVerification = true)
        val winner = assertNotNull(PairPlanner.planPortfolio(req).winner)
        assertTrue(winner.frozenEntryMs >= 2_000)
    }

    @Test
    fun subtleCanSupportAQuietIntroWithoutExceedingTheVocalClashWindow() {
        val input = request(DjLevel.SUBTLE, track("out", 120.0), track("in", 120.0))
        val provider = AcousticProbeProvider { req, plan ->
            val probe = EnvelopeAcousticProbeProvider.probe(req, plan)
            if (plan.overlapDurationMs >= 1_000) probe else probe.copy(windows = probe.windows.map { window ->
                if (window.startFrame in 0 until plan.overlapDurationMs) window.copy(summedLufs = -70.0) else window
            })
        }
        val catalog = BuiltInRecipeCatalog.mergeOverrides(com.music.bitchord.djmix.core.recipes.RecipeRegistry.all())
        val winner = assertNotNull(PairPlanner.planPortfolio(input.copy(acousticProbeProvider = provider,
            excludedRecipeIds = catalog.map { it.id }.filter { it !in setOf("S4", "S5") }.toSet()), catalog).winner)
        assertTrue(winner.overlapDurationMs in 1_000..1_400)
        assertTrue(winner.acousticVerification!!.passed)
    }

    @Test
    fun festivalDubstepStaysBeatmatchedAndOffersThreeDifferentMoves() {
        val pair = request(DjLevel.FESTIVAL, track("out", 140.0), track("in", 150.0))
        val portfolio = PairPlanner.planPortfolio(pair)
        val winner = assertNotNull(portfolio.winner?.choreography)
        assertTrue(winner.beatMatched)
        assertTrue(winner.technique.name in setOf("DROP_SWAP", "DOUBLE_DROP", "CALL_RESPONSE_BASS_DRUM_TRADE"))
        assertEquals(3, portfolio.candidates.map { it.choreography?.technique }.toSet().size)
    }

    @Test
    fun festivalFirewallFiftySeededPairsWithAndWithoutStems() {
        val random = Random(109)
        val cases = listOf(124.0 to 126.0, 140.0 to 150.0, 86.0 to 126.0, 95.0 to 145.0,
            70.0 to 140.0, 78.0 to 80.0, 92.0 to 94.0, 130.0 to 151.0)
        val genres = listOf("HOUSE", "DUBSTEP", "EDM", "POP", "DANCE", "BALLAD", "RNB", "EDM")
        repeat(50) { index ->
            val case = index % cases.size
            val (outBpm, inBpm) = cases[case]
            val jitter = if (index < cases.size) 0.0 else random.nextDouble(-.3, .3)
            val out = track("out-$index", outBpm + jitter, bass = random.nextInt(-37, -14).toFloat())
            val input = request(DjLevel.FESTIVAL, if (case == 5 || case == 6) fading(out) else out,
                track("in-$index", inBpm - jitter)).copy(generation = index.toLong(),
                outGenus = genres[case], inGenus = genres[case], preferNoStemVariant = (index + index / cases.size) % 2 == 0)
            val portfolio = PairPlanner.planPortfolio(input)
            val label = "pair $index: ${out.bpm} -> ${input.inTrack.bpm}, ${portfolio.refusalDetail}"
            assertEquals(3, portfolio.candidates.size, label)
            assertEquals(3, portfolio.candidates.map { it.choreography?.technique }.toSet().size, label)
            assertTrue(portfolio.candidates.all { !it.isLastResort &&
                ForbiddenFxGuard.modeRefusal(input.djLevel, it.recipeId, it.choreography?.technique) == null }, label)
            assertTrue(portfolio.candidates.all {
                val overlapBeats = (it.overlapDurationMs / 1000.0 - it.choreography!!.approachSeconds) *
                    (it.choreography!!.tempoGlide?.overlapBpm ?: input.outTrack.bpm * it.choreography!!.outgoingRate) / 60
                overlapBeats in 31.99..64.01
            }, label)
            if (case == 2) assertTrue(portfolio.winner?.choreography?.technique in setOf(
                DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE, DjTechnique.LOOP_ROLL_DROP_SLAM), label)
        }
    }

    @Test
    fun cooldownExcludesEachOfTheLastThreeMoves() {
        val pair = request(DjLevel.FESTIVAL, track("out", 124.0), track("in", 126.0))
        val history = mutableListOf<DjTechnique>()
        repeat(10) { index ->
            val portfolio = PairPlanner.planPortfolio(pair.copy(generation = index.toLong(), recentTechniques = history.toList()))
            val moves = portfolio.candidates.map { assertNotNull(it.choreography).technique }
            assertEquals(3, moves.size)
            assertTrue(moves.none { it in history.takeLast(3) })
            history += moves.first()
        }
    }

    @Test
    fun midpointUsesHalfPercentPerBarAndRespectsEachModeLimit() {
        val glide = assertNotNull(TempoBridgePlanner.sharedGlide(140.0, 150.0, DjLevel.FESTIVAL))
        assertEquals(145.0, glide.overlapBpm)
        assertEquals(145.0 / 140, glide.outgoingRate, 1e-9)
        assertEquals(145.0 / 150, glide.incomingRate, 1e-9)
        assertEquals(.005, (glide.outgoingRate - 1) / (glide.approachSeconds / (240.0 / 140)), 1e-9)
        assertEquals(.005, (1 - glide.incomingRate) / (glide.settleSeconds / (240.0 / 150)), 1e-9)
        assertEquals(null, TempoBridgePlanner.sharedGlide(100.0, 111.0, DjLevel.CLUB))
        assertEquals(105.5, TempoBridgePlanner.sharedGlide(100.0, 111.0, DjLevel.FESTIVAL)?.overlapBpm)
        assertEquals(0.0, TempoBridgePlanner.sharedGlide(78.0, 80.0, DjLevel.SUBTLE)?.approachSeconds)
    }

    @Test
    fun fadingBalladRescuesTheBedInAllModes() {
        for ((a, b) in listOf(78.0 to 80.0, 92.0 to 94.0)) {
          val out = track("out", a)
          val lufsOnly = out.copy(shortTermLufsCurve = List(16) { if (it < 13) -13f else -20f }, loudSectionP90Lufs = -13f)
          for (level in DjLevel.entries) for (source in listOf(fading(out), lufsOnly)) {
            val winner = assertNotNull(PairPlanner.planPortfolio(request(level, source, track("in", b))).winner)
            val bed = assertNotNull(winner.choreography?.bedCarry, "$level: ${winner.recipeName}")
            assertEquals(16, bed.beats)
          }
        }
    }

    private fun fading(out: TrackAnalysisV3) = out.copy(phraseSpans = listOf(
        DjPhraseSpan(105_000, 128_000, 30, 36, DjPhraseRole.OUTRO_FADING)))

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
            assertNotNull(choice.acousticVerification)
            if (level != DjLevel.SUBTLE) {
                assertEquals(if (level == DjLevel.FESTIVAL) DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE
                    else DjTechnique.POLYRHYTHMIC_ECHO_LOCK, move.technique)
                assertEquals(84.0, 86.0 * move.outgoingRate, .001)
                assertEquals(.75f, move.echoBeats)
                assertFalse(move.beatMatched)
                assertEquals(126.0, request.inTrack.bpm)
            } else {
                assertEquals(DjTechnique.DUB_ECHO_FREEZE, move.technique)
            }
        }
    }

    @Test
    fun twoToOneBridgeRemainsBeatmatched() {
        val move = assertNotNull(TempoBridgePlanner.ratioBridge(70.0, 140.0))
        assertEquals(DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE, move.technique)
        assertEquals(1.0, move.outgoingRate)
        assertEquals(1f, move.echoBeats)
        assertTrue(move.beatMatched)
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
            assertTrue(portfolio.candidates.all { it.acousticVerification != null })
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
        assertEquals(3, attempted.acousticVerification?.repairPasses)
    }

    @Test
    fun festivalRefusesInsteadOfUsingCleanHandoverWhenEveryRenderedMoveClashes() {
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
        assertTrue(portfolio.candidates.isEmpty())
        assertNotNull(portfolio.refusalReason)
    }
}
