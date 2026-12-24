package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AcousticGate
import com.music.bitchord.djmix.core.contracts.AcousticProbeSource
import com.music.bitchord.djmix.core.contracts.AcousticVerdict
import com.music.bitchord.djmix.core.contracts.AcousticVerificationReport
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import com.music.bitchord.djmix.core.recipes.ClubEngineCurves
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The everyday DJ move: a beat-matched phrase blend with a mid-blend bass swap and no stems. */
class PhraseBlendTest {
    @Test
    fun knownClashesSwapMelodyWithoutTransposingEitherDeck() {
        val out = track("a", 124.0)
        for (key in listOf("1B", "6B", "9B")) {
            val request = PlannerRequest(1, out, track("b", 126.0).copy(keyCamelot = key),
                djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
            val plan = assertNotNull(PairPlanner.planPortfolio(request, listOf(BuiltInRecipeCatalog.S2)).candidates.firstOrNull {
                it.choreography?.technique == DjTechnique.PHRASE_BLEND
            }, key)
            assertEquals(0, plan.outgoingPitchSemitones)
            assertEquals(0, plan.incomingPitchSemitones)
            assertTrue(plan.choreography?.melodySwap == true, key)
        }
    }

    @Test
    fun unreconcilableKeysKeepLayeredFestivalMovesWithMelodySwap() {
        val out = track("a", 124.0)
        val incoming = track("b", 126.0)
        val control = PlannerRequest(1, out, incoming, djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        val layered = setOf(DjTechnique.ACAPELLA_RIDE, DjTechnique.STEM_MASHUP_VOCAL_OVER,
            DjTechnique.STAGGERED_STEM_SHUFFLE, DjTechnique.HOOK_INTERPOLATION_TEASE, DjTechnique.DOUBLE_DROP,
            DjTechnique.PHRASE_BLEND, DjTechnique.MUFFLE_FILTER_OPEN, DjTechnique.LR4_BASS_SWAP)
        val baseline = ClubEnginePlanner.generateCandidates(control, BuiltInRecipeCatalog.entries).candidates
        assertTrue(baseline.any { it.choreography?.technique == DjTechnique.PHRASE_BLEND })
        assertTrue(baseline.any { it.choreography?.technique in layered - DjTechnique.PHRASE_BLEND })
        val clash = control.copy(inTrack = incoming.copy(keyCamelot = "9B"))
        val candidates = ClubEnginePlanner.generateCandidates(clash, BuiltInRecipeCatalog.entries).candidates
        for (technique in baseline.mapNotNull { it.choreography?.technique }.filter { it in layered }.distinct()) {
            assertTrue(candidates.any { it.choreography?.technique == technique }, technique.name)
        }
        assertTrue(candidates.all { it.outgoingPitchSemitones == 0 && it.incomingPitchSemitones == 0 })
        assertTrue(candidates.filter { it.choreography?.technique in layered }.all { it.choreography?.melodySwap == true })
        val rankerCandidates = MaestroJointRanker.rank(clash, baseline, 10)
        assertTrue(rankerCandidates.isNotEmpty())
        assertTrue(rankerCandidates.any { it.choreography?.technique in layered })
        assertTrue(rankerCandidates.all { it.outgoingPitchSemitones == 0 && it.incomingPitchSemitones == 0 })
        assertTrue(rankerCandidates.filter { it.choreography?.technique in layered }.all { it.choreography?.melodySwap == true })
    }

    @Test
    fun harmonyQualificationClearsVerificationOnlyWhenPitchOrMelodyChanges() {
        val request = PlannerRequest(1, track("a", 124.0), track("b", 126.0),
            djLevel = DjLevel.CLUB, positionMs = 20_000)
        val plan = assertNotNull(PairPlanner.planPortfolio(request, listOf(BuiltInRecipeCatalog.S2)).winner)
        assertNotNull(plan.acousticVerification)
        for (key in listOf("8A", "8B", "9A", "3A")) {
            val harmony = assertNotNull(LayeringHarmony.forPair(request.copy(inTrack = request.inTrack.copy(keyCamelot = key))))
            assertEquals(plan, harmony.qualify(plan), key)
            val unshifted = harmony.qualify(plan.copy(outgoingPitchSemitones = 1, incomingPitchSemitones = -2))
            assertEquals(plan.copy(acousticVerification = null), unshifted, key)
        }
        val clash = assertNotNull(LayeringHarmony.forPair(request.copy(inTrack = request.inTrack.copy(keyCamelot = "9B"))))
        val swapped = clash.qualify(plan)
        assertEquals(0, swapped.outgoingPitchSemitones)
        assertEquals(0, swapped.incomingPitchSemitones)
        assertTrue(swapped.choreography?.melodySwap == true)
        assertNull(swapped.acousticVerification)
        val verified = swapped.copy(acousticVerification = plan.acousticVerification)
        assertEquals(verified, clash.qualify(verified))
    }

    @Test
    fun harmonyRepairSwapsMelodyEvenWhenTranspositionWouldReduceRoughness() {
        val request = PlannerRequest(1, track("a", 124.0), track("b", 126.0),
            djLevel = DjLevel.CLUB, positionMs = 20_000)
        val plan = assertNotNull(ClubEnginePlanner.generateCandidates(request, listOf(BuiltInRecipeCatalog.S2)).candidates
            .firstOrNull { it.choreography?.technique == DjTechnique.PHRASE_BLEND })
        val clashing = request.copy(
            outTrack = request.outTrack.copy(perBeatChroma = List(request.outTrack.beatsMs.size) { List(12) { if (it == 0) 1f else 0f } }),
            inTrack = request.inTrack.copy(perBeatChroma = List(request.inTrack.beatsMs.size) { List(12) { if (it == 1) 1f else 0f } }),
        )
        val report = AcousticVerificationReport(mapOf(AcousticGate.G6_HARMONY to false), emptyMap(),
            AcousticProbeSource.CUSTOM, verdict = AcousticVerdict.FAILED)
        val repaired = assertNotNull(ArchetypeChoreographer.repair(clashing, plan, report, mutableListOf()))
        assertEquals(0, repaired.outgoingPitchSemitones)
        assertEquals(0, repaired.incomingPitchSemitones)
        assertTrue(repaired.choreography?.melodySwap == true)
    }

    @Test
    fun clubPrefersAStemFreePhraseBlendForMatchableTempos() {
        val request = PlannerRequest(1, track("a", 124.0), track("b", 126.0), djLevel = DjLevel.CLUB, positionMs = 20_000)
        val winner = assertNotNull(PairPlanner.planPortfolio(request).winner)
        val move = assertNotNull(winner.choreography)
        assertEquals(DjTechnique.PHRASE_BLEND, move.technique)
        assertTrue(winner.requiredStems.isEmpty(), "no stems: ${winner.requiredStems}")
        assertTrue((winner.recipeParams["overlapBars"] ?: 0.0) >= 8.0, "bars ${winner.recipeParams}")
        // The bass swap (strike) sits halfway through the blend.
        val curves = ClubEngineCurves(winner, move)
        val mid = curves.hold + (curves.release - curves.hold) / 2
        assertTrue(abs(curves.strike - mid) <= curves.beat, "strike ${curves.strike} mid $mid")
    }

    @Test
    fun blendCurvesBringBInUnderAAndTradeBassOverOneBeat() {
        val request = PlannerRequest(1, track("a", 124.0), track("b", 124.0), djLevel = DjLevel.CLUB, positionMs = 20_000)
        val plan = assertNotNull(ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .firstOrNull { it.choreography?.technique == DjTechnique.PHRASE_BLEND && it.choreography?.craft == null })
        val curves = ClubEngineCurves(plan, plan.choreography!!)
        val outGain = curves.fader(DeckTarget.OUT)
        val inGain = curves.fader(DeckTarget.IN)
        fun at(times: List<Double>, values: List<Float>, t: Double): Float {
            val i = times.indexOfLast { it <= t }.coerceIn(0, times.lastIndex)
            if (i == times.lastIndex) return values.last()
            val u = ((t - times[i]) / (times[i + 1] - times[i])).coerceIn(0.0, 1.0)
            return (values[i] + (values[i + 1] - values[i]) * u).toFloat()
        }
        // B is silent before it is cued, the faders meet at the swap, and the deck ends are clean.
        assertEquals(0f, at(inGain.timesSec, inGain.values, curves.hold - .01))
        assertEquals(.8f, at(inGain.timesSec, inGain.values, curves.strike), .02f)
        assertEquals(.8f, at(outGain.timesSec, outGain.values, curves.strike), .02f)
        assertEquals(0f, outGain.values.last(), 1e-3f)
        assertEquals(1f, inGain.values.last(), 1e-3f)
        // Halfway into B's entry it is clearly audible, not held back until the end.
        assertTrue(at(inGain.timesSec, inGain.values, curves.hold + (curves.strike - curves.hold) / 2) > .45f)

        val lowIn = curves.rackLanes(DeckTarget.IN).first { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        val lowOut = curves.rackLanes(DeckTarget.OUT).first { it.kind == Vc109LaneKind.LR4_LOW_GAIN }
        assertEquals(0f, at(lowIn.timesSec, lowIn.values, curves.strike - curves.beat * .6))
        assertEquals(1f, at(lowIn.timesSec, lowIn.values, curves.strike + curves.beat * .6))
        // A's bass has already breathed out before B's lands: the two never sound together.
        assertEquals(0f, at(lowOut.timesSec, lowOut.values, curves.strike - curves.beat * .6))
        assertEquals(0f, at(lowOut.timesSec, lowOut.values, curves.strike + curves.beat * .6))
    }

    @Test
    fun theBlendIsNotRotatedAwayLikeATrick() {
        val request = PlannerRequest(1, track("a", 124.0), track("b", 125.0), djLevel = DjLevel.CLUB, positionMs = 20_000,
            recentTechniques = listOf(DjTechnique.PHRASE_BLEND, DjTechnique.PHRASE_BLEND))
        assertEquals(DjTechnique.PHRASE_BLEND, PairPlanner.planPortfolio(request).winner?.choreography?.technique)
    }

    @Test
    fun festivalOffersPeakMovesAndABeatMatchedBlendNeverAPassiveFade() {
        val request = PlannerRequest(1, track("a", 124.0), track("b", 126.0), djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        val offered = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
        val techniques = offered.mapNotNull { it.choreography?.technique }.toSet()
        // The everyday blend is a Festival move between earned peaks, but only as the beat-matched, stem-free S2 blend.
        val blends = offered.filter { it.choreography?.technique == DjTechnique.PHRASE_BLEND }
        assertTrue(blends.isNotEmpty(), "Festival offers the blend between its peak moves: $techniques")
        assertTrue(blends.all { it.recipeId == "S2" && it.choreography?.beatMatched == true && it.requiredStems.isEmpty() }, "$blends")
        // Peak techniques stay available alongside native blends; plain fades and hard echo-outs never do.
        assertTrue(techniques.any { it in setOf(DjTechnique.DROP_SWAP, DjTechnique.DOUBLE_DROP, DjTechnique.RISER_BUILD_DROP,
            DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE) }, "peak moves still offered: $techniques")
        assertTrue(offered.none { it.recipeId in setOf("F2", "F7", "F9", "S4", "S5") }, "${offered.map { it.recipeId }}")
        assertTrue(techniques.none { it in setOf(DjTechnique.BREATH_CROSSFADE, DjTechnique.CLEAN_PHRASE_HANDOVER) }, "$techniques")
        assertTrue(offered.all { ForbiddenFxGuard.modeRefusal(DjLevel.FESTIVAL, it.recipeId) == null })
        // What the ranker keeps is still Festival's own beat-matched play.
        val ranked = PairPlanner.planPortfolio(request).candidates
        assertTrue(ranked.isNotEmpty() && ranked.all { it.djLevel == DjLevel.FESTIVAL && it.choreography?.beatMatched == true })
    }

    @Test
    fun festivalLoopRollIsForTemposNothingCanBlendNeverTheDefaultSlam() {
        // 124 vs 126 with no drops: a shared glide exists, so the slam is penalised and never wins.
        val matchable = PlannerRequest(1, track("a", 124.0), track("b", 126.0), djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        for (dry in listOf(false, true)) {
            val portfolio = PairPlanner.planPortfolio(matchable.copy(preferNoStemVariant = dry))
            val winner = assertNotNull(portfolio.winner, portfolio.refusalDetail)
            assertEquals(DjLevel.FESTIVAL, winner.djLevel, "dry=$dry")
            assertTrue(winner.choreography?.technique != DjTechnique.LOOP_ROLL_DROP_SLAM,
                "dry=$dry: ${winner.choreography?.technique} won a matchable pair")
        }
        // 100 vs 140: no shared glide, long sweep or ratio bridge reaches, so Festival still plans, with the slam.
        assertNull(TempoBridgePlanner.sharedGlide(100.0, 140.0, DjLevel.FESTIVAL))
        assertNull(TempoBridgePlanner.longSweepRatio(100.0, 140.0))
        assertNull(TempoBridgePlanner.ratioBridge(100.0, 140.0))
        val wide = PlannerRequest(1, track("a", 100.0), track("b", 140.0), djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        val widePortfolio = PairPlanner.planPortfolio(wide)
        val slam = assertNotNull(widePortfolio.winner, widePortfolio.refusalDetail)
        assertEquals(DjLevel.FESTIVAL, slam.djLevel)
        assertTrue(slam.placementReasons.none { it.startsWith("Degraded") }, "${slam.placementReasons}")
        assertEquals(DjTechnique.LOOP_ROLL_DROP_SLAM, slam.choreography?.technique)
    }

    @Test
    fun loopRollKeepsIncomingClosedWhenIncomingSingsThroughEveryRollWindow() {
        // 100 vs 140 reaches only the slam (see above). B singing throughout its entry
        // window must not remove the move: every safe roll is the B-closed execution.
        val singing = track("b", 140.0).copy(
            vocalPresence50fps = List((220_000 / 20).toInt()) { .9f })
        val request = PlannerRequest(1, track("a", 100.0), singing, djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        val rolls = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .filter { it.choreography?.technique == DjTechnique.LOOP_ROLL_DROP_SLAM }
        assertTrue(rolls.isNotEmpty(), "loop roll must stay offered when B sings")
        val safe = rolls.filter { it.recipeParams["beatRollSafe"] == 1.0 }
        assertTrue(safe.isNotEmpty(), "outgoing-safe rolls: ${rolls.map { it.recipeParams }}")
        assertTrue(safe.all { it.recipeParams["rollIncomingClosed"] == 1.0 },
            "every safe roll keeps B closed until the slam: ${safe.map { it.recipeParams }}")
    }

    @Test
    fun loopRollStaysOpenWhenIncomingIsSilentThroughTheRoll() {
        val request = PlannerRequest(1, track("a", 100.0), track("b", 140.0), djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        val rolls = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .filter { it.choreography?.technique == DjTechnique.LOOP_ROLL_DROP_SLAM }
        assertTrue(rolls.isNotEmpty())
        assertTrue(rolls.none { it.recipeParams["rollIncomingClosed"] == 1.0 },
            "silent B: no placement needs the closed execution: ${rolls.map { it.recipeParams }}")
    }

    @Test
    fun loopRollPrefersAVocalFreePlacementOverKeepingIncomingClosed() {
        // B sings only around the first placement's incoming window (~5-20 s); the later
        // placement's roll window is vocal-free on both sides and must win over the
        // closed fallback, so B is never kept closed anywhere in the pool.
        val partlySinging = track("b", 140.0).copy(
            vocalPresence50fps = List((220_000 / 20).toInt()) { if (it * 20L in 5_000L..20_000L) .9f else 0f })
        val request = PlannerRequest(1, track("a", 100.0), partlySinging, djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        val rolls = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .filter { it.choreography?.technique == DjTechnique.LOOP_ROLL_DROP_SLAM }
        assertTrue(rolls.isNotEmpty())
        assertTrue(rolls.none { it.recipeParams["rollIncomingClosed"] == 1.0 },
            "a both-sides-clean placement exists, so B is never kept closed: ${rolls.map { it.recipeParams }}")
    }

    @Test
    fun halfTimePairsFoldIntoABlendInsteadOfACut() {
        // Key Beats (151.9) into Saucin' (72.6, i.e. 145.2 at double time): a 4.4% gap once folded.
        val request = PlannerRequest(1, track("fast", 151.9), track("half", 72.6), djLevel = DjLevel.CLUB, positionMs = 20_000)
        val winner = assertNotNull(PairPlanner.planPortfolio(request).winner)
        val move = assertNotNull(winner.choreography)
        assertEquals(DjTechnique.PHRASE_BLEND, move.technique)
        // Both decks meet at a shared tempo: A's beat and B's folded beat agree.
        if (move.blendTempoClock != null) {
            for (u in listOf(0.0, .5, 1.0)) {
                val clock = assertNotNull(move.blendTempoClock)
                val time = clock.holdSeconds + (clock.releaseSeconds - clock.holdSeconds) * u
                assertEquals(151.9 * clock.rate(com.music.bitchord.djmix.core.contracts.DeckTarget.OUT, time),
                    72.6 * 2 * clock.rate(com.music.bitchord.djmix.core.contracts.DeckTarget.IN, time), 1e-3)
            }
        } else assertEquals(151.9 * move.outgoingRate, 72.6 * 2 * move.incomingRate, 1e-6)
        assertTrue(abs(move.incomingRate - 1) < .05 && abs(move.outgoingRate - 1) < .05, "$move")
    }

    @Test
    fun farTemposDoNotPhraseBlend() {
        val request = PlannerRequest(1, track("a", 100.0), track("b", 128.0), djLevel = DjLevel.CLUB, positionMs = 20_000)
        assertTrue(PairPlanner.planPortfolio(request).candidates.none {
            it.choreography?.technique == DjTechnique.PHRASE_BLEND && it.choreography?.longSweep != true &&
                it.choreography?.craft == null })
    }

    @Test
    fun bothOctaveDirectionsSustainFestivalMovesWithASharedPulse() {
        for ((outBpm, inBpm, fold) in listOf(Triple(151.9, 72.6, 2.0), Triple(72.6, 153.8, .5))) {
            for (level in DjLevel.entries) {
                val request = PlannerRequest(1, track("a", outBpm), track("b", inBpm), djLevel = level, positionMs = 20_000)
                val winner = assertNotNull(PairPlanner.planPortfolio(request).winner, "$outBpm → $inBpm ($level)")
                if (level == DjLevel.FESTIVAL) assertEquals(DjLevel.FESTIVAL, winner.djLevel)
                val move = assertNotNull(winner.choreography)
                assertTrue(move.beatMatched && !move.nativeDrop, "$level: $move")
                assertNotNull(move.tempoGlide)
                val clock = move.blendTempoClock
                if (clock != null) {
                    for (u in listOf(0.0, .5, 1.0)) {
                        val time = clock.holdSeconds + (clock.releaseSeconds - clock.holdSeconds) * u
                        assertEquals(outBpm * clock.rate(com.music.bitchord.djmix.core.contracts.DeckTarget.OUT, time),
                            inBpm * fold * clock.rate(com.music.bitchord.djmix.core.contracts.DeckTarget.IN, time), 1e-3)
                    }
                    assertEquals(0.0, move.tempoGlide?.settleSeconds)
                } else assertEquals(outBpm * move.outgoingRate, inBpm * fold * move.incomingRate, 1e-8)
                assertTrue(maxOf(abs(move.outgoingRate - 1), abs(move.incomingRate - 1)) < .12)
                val beforeStrike = (winner.swapDownbeatMs - winner.frozenExitMs) / 1000.0 - move.approachSeconds
                assertTrue(beforeStrike >= 4 * winner.barDurationMs / 1000.0 - .01, "$level: $beforeStrike seconds")
            }
        }
    }

    @Test
    fun nativeStemRequestsFollowTheLanesInsteadOfTheRecipeMetadata() {
        fun withArrival(track: TrackAnalysisV3, at: Long) = track.copy(structure = track.structure.copy(
            sections = listOf(StructureSectionV3(0, at, type = SectionType.INSTRUMENTAL, energy = .7f, loopable = true),
                StructureSectionV3(at, track.durationMs, type = SectionType.CHORUS, energy = .95f))))
        // A true double drop now needs verified craft drops on both sides; give each track one.
        fun withVerifiedDrop(track: TrackAnalysisV3, dropBar: Int): TrackAnalysisV3 {
            val totalBars = 110
            return track.copy(craft = com.music.bitchord.djmix.core.contracts.CraftFeaturesV1(
                barStartMs = (0 until totalBars).map { it * 2000L }, endMs = track.durationMs,
                phraseOffset = 0, phraseOffset8 = 0, phraseConfidence = 1f,
                subDb = List(totalBars) { bar ->
                    when {
                        bar in (dropBar - 4) until dropBar -> -35f
                        bar in dropBar until dropBar + 4 -> -10f
                        else -> -20f
                    }
                }, lowMidDb = List(totalBars) { -20f }, midDb = List(totalBars) { -20f },
                highDb = List(totalBars) { -24f }, rmsDb = List(totalBars) { -14f },
                onsetRate = List(totalBars) { 4f }, vocal = List(totalBars) { 0f },
                payoff = List(totalBars) { 0f }, coreRmsDb = -14f,
                payoffs = listOf(com.music.bitchord.djmix.core.contracts.PayoffBar(
                    bar = dropBar, timeMs = dropBar * 2000L,
                    kind = com.music.bitchord.djmix.core.contracts.PayoffKind.DROP,
                    score = .9f, subRiseDb = 20f, buildTension = .8f)),
            ))
        }
        val request = PlannerRequest(1,
            withVerifiedDrop(withArrival(track("a", 120.0), 192_000), 88),
            withVerifiedDrop(withArrival(track("b", 120.0), 32_000), 20),
            djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        val catalog = BuiltInRecipeCatalog.entries
        val required = ClubEnginePlanner.generateCandidates(request, catalog).candidates
            .associate { it.choreography?.technique to it.requiredStems }
        for (technique in listOf(DjTechnique.MUFFLE_FILTER_OPEN, DjTechnique.LR4_BASS_SWAP, DjTechnique.DROP_SWAP,
            DjTechnique.RISER_BUILD_DROP, DjTechnique.DOUBLE_DROP, DjTechnique.LOOP_EXTEND_RIDE, DjTechnique.HOOK_INTERPOLATION_TEASE)) {
            assertEquals(emptySet(), required[technique], technique.name)
        }
        val vocalRide = StemKind.entries.map { DeckStemRequirement(DeckTarget.OUT, it) }.toSet()
        assertEquals(vocalRide, required[DjTechnique.ACAPELLA_RIDE])
        assertEquals(vocalRide, required[DjTechnique.STEM_MASHUP_VOCAL_OVER])
        val drums = DeckTarget.entries.map { DeckStemRequirement(it, StemKind.DRUMS) }.toSet()
        assertEquals(drums, required[DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE])
        assertEquals(drums + DeckTarget.entries.map { DeckStemRequirement(it, StemKind.OTHER) }, required[DjTechnique.STAGGERED_STEM_SHUFFLE])
        val dry = ClubEnginePlanner.generateCandidates(request.copy(preferNoStemVariant = true), BuiltInRecipeCatalog.entries).candidates
        assertTrue(dry.isNotEmpty())
        assertTrue(dry.all { it.requiredStems.isEmpty() })
        assertTrue(dry.none { it.choreography?.technique in setOf(DjTechnique.ACAPELLA_RIDE,
            DjTechnique.STEM_MASHUP_VOCAL_OVER, DjTechnique.STAGGERED_STEM_SHUFFLE, DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE) })
    }

    @Test
    fun rankerUsesBothSidesOfTheActualLandingNotBEntryOrJustA() {
        val a = track("a", 120.0)
        val b = track("b", 120.0)
        val initial = PlannerRequest(1, a, b, djLevel = DjLevel.CLUB, positionMs = 20_000)
        val plan = ClubEnginePlanner.generateCandidates(initial, listOf(BuiltInRecipeCatalog.S2)).candidates
            .first { it.choreography?.technique == DjTechnique.PHRASE_BLEND }
        val aStart = plan.outgoingAt(plan.approachMs)
        val bStrike = plan.recipeParams[MusicalEventAlignment.IN_SOURCE_MS]?.roundToLong()
            ?: plan.incomingAt((plan.swapDownbeatMs - plan.frozenExitMs).toDouble())
        assertTrue(abs(bStrike - plan.frozenEntryMs) > 500, "Need a nontrivial source clock")
        val markedA = a.copy(structure = a.structure.copy(phrases = listOf(PhraseBoundaryV3(aStart))))
        fun parts(mark: Long, role: SectionType? = null, confidence: Float = 1f): Map<String, Double> {
            val sections = role?.let { listOf(StructureSectionV3(bStrike, b.durationMs, type = it, confidence = .95f)) }
                ?: emptyList()
            val input = initial.copy(outTrack = markedA, inTrack = b.copy(structure = SongStructureV3(
                phrases = listOf(PhraseBoundaryV3(mark, confidence = confidence)), sections = sections)))
            return MaestroJointRanker.scored(input, listOf(plan)).single().second.parts
        }
        val joint = parts(bStrike)
        assertEquals(1.0, joint["phrase"])
        assertEquals(1.0, joint["incomingLandingFit"])
        for (unearned in listOf(parts(plan.frozenEntryMs), parts(bStrike, confidence = .2f),
                parts(bStrike, role = SectionType.OUTRO), parts(bStrike, role = SectionType.SILENCE))) {
            assertEquals(1.0, unearned["outgoingPhraseFit"])
            assertTrue(unearned.getValue("phrase") < joint.getValue("phrase"))
        }
    }

    @Test
    fun keyClashPhraseBlendStaysDryEvenWithReadyStems() {
        val request = PlannerRequest(1, track("a", 120.0), track("b", 120.0).copy(keyCamelot = "2B"),
            djLevel = DjLevel.CLUB, positionMs = 20_000, stemsExpected = true, stemReadiness = StemReadiness { true })
        val blends = ClubEnginePlanner.candidatePool(request, listOf(BuiltInRecipeCatalog.S2)).candidates
            .filter { it.choreography?.technique == DjTechnique.PHRASE_BLEND && it.choreography?.craft == null }
        val clashing = blends.filter { it.recipeParams["phraseKeyClash"] == 1.0 }
        assertTrue(clashing.isNotEmpty(), "no key-clash phrase blend generated")
        assertTrue(clashing.all { it.requiredStems.isEmpty() && it.recipeParams["phraseDrumLead"] == 0.0 })
        assertTrue(blends.none { it.planId.endsWith("-drumlead") })
        val unavailable = ClubEnginePlanner.candidatePool(request.copy(stemReadiness = StemReadiness { false }),
            listOf(BuiltInRecipeCatalog.S2))
        assertTrue(unavailable.candidates.any { it.choreography?.technique == DjTechnique.PHRASE_BLEND })
        assertTrue(unavailable.candidates.all { it.requiredStems.isEmpty() })
    }

    @Test
    fun absentVocalEvidenceDoesNotEarnClashFreeSustainedBonus() {
        val request = PlannerRequest(1, track("a", 120.0).copy(vocalPresence50fps = emptyList()),
            track("b", 120.0).copy(vocalPresence50fps = emptyList()), djLevel = DjLevel.CLUB, positionMs = 20_000)
        val candidates = ClubEnginePlanner.generateCandidates(request, listOf(BuiltInRecipeCatalog.S2)).candidates
            .filter { it.choreography?.technique == DjTechnique.PHRASE_BLEND && it.choreography?.craft == null &&
                (it.recipeParams["overlapBars"] ?: 0.0) >= 15.5 }
        val scores = MaestroJointRanker.scored(request, candidates)
        assertTrue(scores.isNotEmpty())
        assertTrue(scores.all { it.second.parts["vocalUnknown"] == 1.0 &&
            it.second.parts["sustainedBlendCredit"] == 0.0 && it.second.parts["defaultLongBlend"] == 0.0 })
    }

    @Test
    fun longBlendFinishesOnTheGrooveWhenAHoldsThroughTheQuietIntro() {
        // 120 BPM, 2 s bars. B is quiet for 16 bars, then its groove arrives at 32 s.
        val groove = 32_000L
        val incoming = track("b", 120.0).copy(energyCurve = List(220) { if (it < 32) .1f else .85f })
        fun blends(out: TrackAnalysisV3) = ClubEnginePlanner.generateCandidates(
            PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 20_000, preferNoStemVariant = true),
            BuiltInRecipeCatalog.entries,
        ).candidates.filter { it.choreography?.technique == DjTechnique.PHRASE_BLEND }
        fun quietEntry(plan: TransitionPlanV1) = plan.frozenEntryMs < groove - 2_000
        fun takeover(plan: TransitionPlanV1) = plan.incomingAt((plan.swapDownbeatMs - plan.frozenExitMs).toDouble())

        val steady = blends(track("a", 120.0)).filter(::quietEntry)
        assertTrue(steady.isNotEmpty(), "a steady A must offer a blend that starts in B's intro")
        assertTrue(steady.all { abs(takeover(it) - groove) <= 40 }, "takeovers ${steady.map(::takeover)}")

        // A is loud when the blend starts but falls away before the landing: nobody would carry the intro.
        val falling = track("a", 120.0).copy(energyCurve = List(220) { if (it < 172) .75f else .1f })
        val exposed = blends(falling).filter { quietEntry(it) && it.frozenExitMs in 156_000..164_000 && it.swapDownbeatMs > 172_000 }
        assertTrue(exposed.isEmpty(), "exposed ${exposed.map { Triple(it.frozenExitMs, it.frozenEntryMs, it.swapDownbeatMs) }}")
    }

    private fun track(id: String, bpm: Double): TrackAnalysisV3 {
        val duration = 220_000L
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
