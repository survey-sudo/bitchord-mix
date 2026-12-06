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
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.random.Random
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Vc108ChoreographyTest {
    @Test
    fun dryClubAndFestivalSkipEveryMoveThatActuallyConsumesStems() {
        val stemMoves = setOf(DjTechnique.ACAPELLA_RIDE, DjTechnique.STAGGERED_STEM_SHUFFLE,
            DjTechnique.STEM_MASHUP_VOCAL_OVER, DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE)
        for (level in listOf(DjLevel.CLUB, DjLevel.FESTIVAL)) {
            val input = request(level, track("out", 124.0), track("in", 126.0))
            val generated = ClubEnginePlanner.generateCandidates(input, BuiltInRecipeCatalog.entries).candidates
            assertTrue(generated.isNotEmpty())
            assertTrue(generated.all { it.choreography?.technique !in stemMoves && it.requiredStems.isEmpty() })
            val selected = PairPlanner.planPortfolio(input)
            assertTrue(selected.candidates.isNotEmpty())
            assertTrue(selected.candidates.all { it.djLevel == level && it.choreography?.technique !in stemMoves && it.requiredStems.isEmpty() })
            val withStems = ClubEnginePlanner.generateCandidates(input.copy(preferNoStemVariant = false),
                BuiltInRecipeCatalog.entries).candidates
            val expected = if (level == DjLevel.CLUB) stemMoves - setOf(DjTechnique.STEM_MASHUP_VOCAL_OVER,
                DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE) else stemMoves
            for (technique in expected) {
                val movePlans = withStems.filter { it.choreography?.technique == technique }
                assertTrue(movePlans.isNotEmpty(), "$level/$technique remains available with stems")
                assertTrue(movePlans.all { it.requiredStems.isNotEmpty() })
            }
        }
    }

    @Test
    fun festivalAdaptsToASixteenBeatExitRunwayWithoutRelaxingMinimumExit() {
        val out = track("short", 120.0).copy(durationMs = 34_000, minSafeExitMs = 24_000,
            beatsMs = (0L..34_000 step 500).toList(), downbeatsMs = (0L..34_000 step 2_000).toList(),
            vocalPresence50fps = List(1_700) { 0f }, energyCurve = List(34) { .70f },
            structure = SongStructureV3(
                sections = listOf(StructureSectionV3(24_000, 34_000, type = SectionType.OUTRO, energy = .70f, loopable = true)),
                phrases = listOf(PhraseBoundaryV3(24_000, 12)),
            ))
        val req = request(DjLevel.FESTIVAL, out, track("in", 120.0)).copy(positionMs = 0)
        val winner = assertNotNull(PairPlanner.planPortfolio(req).winner)
        assertTrue(winner.frozenExitMs >= 24_000)
        assertTrue(winner.overlapDurationMs >= 8_000, "$winner")
        val move = assertNotNull(winner.choreography)
        val loopStart = assertNotNull(move.outgoingLoopStartSec)
        val loopEnd = assertNotNull(move.outgoingLoopEndSec)
        assertTrue(loopStart * 1000 >= winner.frozenExitMs)
        assertTrue(loopEnd * 1000 <= 33_450)
        assertTrue(loopEnd - loopStart in setOf(4.0, 8.0))
        assertWholeLoopRelease(move)
        assertEquals(null, ForbiddenFxGuard.modeRefusal(req.djLevel, winner.recipeId, winner.choreography?.technique))
    }

    @Test
    fun nativeDropHoldsIncomingAfterSoloTempoApproach() {
        val pair = request(DjLevel.CLUB, track("out", 86.0), track("in", 126.0))
        val portfolio = PairPlanner.planPortfolio(pair)
        val plan = assertNotNull(portfolio.candidates.firstOrNull {
            it.choreography?.nativeDrop == true && it.choreography.approachSeconds > 0
        })
        val hold = plan.recipeParams.getValue("incomingHoldSec")
        assertTrue(hold > plan.choreography!!.approachSeconds)
        assertEquals((plan.swapDownbeatMs - plan.frozenExitMs) / 1000.0, hold)
    }

    @Test
    fun immediateIncomingVocalIsNotRepeatedAsAMuffledTeaser() {
        val incoming = track("in", 120.0).copy(vocalPresence50fps = List(6_400) { if (it < 100) .9f else 0f })
        val req = request(DjLevel.FESTIVAL, track("out", 120.0), incoming).copy()
        val winner = assertNotNull(PairPlanner.planPortfolio(req).winner)
        assertNull(assertNotNull(winner.choreography).incomingLoopStartSec)
    }

    @Test
    fun subtleCanUseQuietHandoverWithoutTreatingEnvelopeEstimatesAsPcmVetoes() {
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
        assertTrue(winner.overlapDurationMs in 2_500..4_000, "$winner")
        assertTrue(winner.acousticVerification!!.passed)
        assertTrue(winner.acousticVerification!!.hardDefects.isEmpty())
    }

    @Test
    fun festivalDubstepStaysBeatmatchedAndOffersThreeDifferentMoves() {
        val pair = request(DjLevel.FESTIVAL, track("out", 140.0), track("in", 150.0))
        val portfolio = PairPlanner.planPortfolio(pair)
        val winner = assertNotNull(portfolio.winner?.choreography)
        assertTrue(winner.beatMatched)
        // The beat-matched Phrase Blend may lead (or sit among the choices) between peak moves; peak moves are still offered.
        val peakMoves = setOf(DjTechnique.DROP_SWAP, DjTechnique.DOUBLE_DROP, DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE)
        assertTrue(winner.technique in peakMoves + DjTechnique.PHRASE_BLEND, "${winner.technique}")
        val techniques = portfolio.candidates.map { it.choreography?.technique }
        assertTrue(techniques.any { it in peakMoves }, "peak moves offered: $techniques")
        assertEquals(3, techniques.toSet().size)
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
            assertTrue(portfolio.candidates.size in 1..(if (case in 2..3) 2 else 3), label)
            assertEquals(portfolio.candidates.size, portfolio.candidates.map { it.choreography?.technique?.signatureMove }.toSet().size, label)
            assertTrue(portfolio.candidates.all { !it.isLastResort &&
                ForbiddenFxGuard.modeRefusal(input.djLevel, it.recipeId, it.choreography?.technique) == null }, label)
            assertTrue(portfolio.candidates.all {
                val overlapBeats = (it.overlapDurationMs / 1000.0 - it.choreography!!.approachSeconds) *
                    (it.choreography!!.tempoGlide?.overlapBpm ?: input.outTrack.bpm * it.choreography!!.outgoingRate) / 60
                overlapBeats in 3.99..65.01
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
            // At Festival the blend rotates like every move: none of the last three come back.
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
        assertEquals(105.5, TempoBridgePlanner.sharedGlide(100.0, 111.0, DjLevel.CLUB)?.overlapBpm)
        assertEquals(105.5, TempoBridgePlanner.sharedGlide(100.0, 111.0, DjLevel.FESTIVAL)?.overlapBpm)
        assertEquals(null, TempoBridgePlanner.sharedGlide(100.0, 113.0, DjLevel.CLUB))
        assertEquals(null, TempoBridgePlanner.sharedGlide(100.0, 113.0, DjLevel.FESTIVAL))
        assertEquals(null, TempoBridgePlanner.sharedGlide(100.0, 105.0, DjLevel.SUBTLE))
        assertEquals(0.0, TempoBridgePlanner.sharedGlide(78.0, 80.0, DjLevel.SUBTLE)?.approachSeconds)
    }

    @Test
    fun fadingBalladUsesModeCompatibleTransitionsAndQuantizedOutroLoops() {
        for ((a, b) in listOf(78.0 to 80.0, 92.0 to 94.0)) {
          val out = track("out", a)
          val lufsOnly = out.copy(shortTermLufsCurve = List(16) { if (it < 13) -13f else -20f }, loudSectionP90Lufs = -13f)
          for (level in DjLevel.entries) for (source in listOf(fading(out), lufsOnly)) {
            val winner = assertNotNull(PairPlanner.planPortfolio(request(level, source, track("in", b))).winner)
            val move = assertNotNull(winner.choreography)
            assertEquals(null, ForbiddenFxGuard.modeRefusal(level, winner.recipeId, move.technique))
            val end = move.outgoingLoopEndSec
            if (end != null) {
                val start = assertNotNull(move.outgoingLoopStartSec)
                val downbeats = source.downbeatsMs
                val bars = downbeats.indexOf((end * 1000).roundToLong()) - downbeats.indexOf((start * 1000).roundToLong())
                assertTrue(bars in setOf(2, 4))
                assertWholeLoopRelease(move)
            }
          }
        }
    }

    private fun assertWholeLoopRelease(move: Vc108Choreography) {
        val length = assertNotNull(move.outgoingLoopEndSec) - assertNotNull(move.outgoingLoopStartSec)
        val elapsed = assertNotNull(move.outgoingLoopReleaseMixSec) - assertNotNull(move.outgoingLoopStartMixSec)
        val cycles = elapsed * move.outgoingRate / length
        assertTrue(cycles >= 1 - 1e-6)
        assertEquals(cycles.roundToLong().toDouble(), cycles, 1e-6)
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
            assertNotNull(choice.acousticVerification)
            if (level != DjLevel.SUBTLE) {
                assertEquals(DjArchetypeFamily.TEMPO_BRIDGE, move.family)
                assertEquals(DjTechnique.POLYRHYTHMIC_3_2_AND_HALF_DOUBLE_BRIDGE, move.technique)
                assertEquals(84.0, 86.0 * move.outgoingRate, .001)
                assertEquals(2f / 3f, move.echoBeats)
                assertFalse(move.beatMatched)
                assertEquals(1.0, move.incomingRate)
            } else {
                assertEquals(DjArchetypeFamily.VELVET_ORGANIC_FLOW, move.family)
                assertEquals(1.0, move.outgoingRate)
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
        assertTrue(winners.all { ForbiddenFxGuard.modeRefusal(DjLevel.FESTIVAL, it.recipeId, it.choreography?.technique) == null })
        val subtle = request(DjLevel.SUBTLE, out.copy(minSafeExitMs = 88_000), inn.copy(recommendedCueInMs = 1_000))
            .copy(outGenus = "BALLAD", inGenus = "RNB")
        val winner = assertNotNull(PairPlanner.planPortfolio(subtle).winner)
        assertTrue(winner.frozenExitMs >= 88_000 && winner.frozenEntryMs >= 1_000)
        assertTrue(winner.choreography?.hardVocalCut == false)
        assertEquals(null, ForbiddenFxGuard.modeRefusal(DjLevel.SUBTLE, winner.recipeId, winner.choreography?.technique))
        assertTrue(winner.acousticVerification!!.hardDefects.isEmpty())
    }

    @Test
    fun festivalDoesNotRepeatTheSameSignatureMove() {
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
        assertTrue(next.choreography?.technique?.signatureMove != fresh.choreography?.technique?.signatureMove)
        assertEquals(null, ForbiddenFxGuard.modeRefusal(DjLevel.FESTIVAL, next.recipeId, next.choreography?.technique))
    }

    @Test
    fun verifierReportsMusicalWarningsWithoutTurningThemIntoVetoes() {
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
        assertTrue(listOf(AcousticGate.G1_PHRASE, AcousticGate.G3_SUB_BASS, AcousticGate.G6_HARMONY).all { failed.gates[it] == false })
        assertTrue(AcousticGate.G2_DUAL_VOCAL in failed.unavailableEvidence)
        val attempted = AcousticMixVerifier.verifyWithRepair(input, plan, provider)
        assertEquals(failed, attempted.acousticVerification)
        assertEquals(plan, attempted.copy(acousticVerification = plan.acousticVerification))
    }

    @Test
    fun festivalNeverLabelsACleanHandoverAsFestivalWhenEveryRenderedMoveClips() {
        val input = request(DjLevel.FESTIVAL, track("out", 120.0), track("in", 120.0))
        val provider = AcousticProbeProvider { request, plan ->
            val probe = EnvelopeAcousticProbeProvider.probe(request, plan)
            if (plan.choreography?.technique == DjTechnique.BREATH_CROSSFADE) probe else probe.copy(windows =
                probe.windows.map { window ->
                    if (window.startFrame in 0 until plan.overlapDurationMs) {
                        window.copy(truePeakDbtp = 0.0)
                    } else window
                }, source = com.music.bitchord.djmix.core.contracts.AcousticProbeSource.CUSTOM)
        }
        val portfolio = PairPlanner.planPortfolio(input.copy(acousticProbeProvider = provider))
        // Festival and Club clip on every move they can play. Rather than hard-cut, the ladder's last rung is
        // SUBTLE, where the clean handover lives: it is planned, labelled and legal as SUBTLE, and says so. It
        // is never presented as a Festival (or Club) move.
        assertTrue(portfolio.candidates.isNotEmpty(), "${portfolio.refusalDetail}")
        for (plan in portfolio.candidates) {
            assertEquals(DjLevel.SUBTLE, plan.djLevel)
            assertEquals(DjTechnique.BREATH_CROSSFADE, plan.choreography?.technique)
            assertDegraded(plan, DjLevel.FESTIVAL, "clean handover")
        }
    }
}
