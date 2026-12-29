package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrueDoubleDropPlannerTest {

    private fun track(
        id: String, bpm: Double, payoffBar: Int, payoffKind: PayoffKind = PayoffKind.DROP,
        key: String = "8A", keyConfidence: Float = .9f, breakdown: Boolean = true,
    ): TrackAnalysisV3 {
        val duration = 240_000L
        val beatMs = 60_000.0 / bpm
        val beats = (0 until (duration / beatMs).toInt()).map { (it * beatMs).roundToLong() }
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        val payoffMs = downbeats[payoffBar]
        val bars = downbeats.size
        val craft = CraftFeaturesV1(
            barStartMs = downbeats, endMs = duration,
            phraseOffset = 0, phraseOffset8 = 0, phraseConfidence = 1f,
            subDb = List(bars) { bar ->
                when {
                    breakdown && bar in (payoffBar - 4) until payoffBar -> -35f
                    breakdown && bar in payoffBar until payoffBar + 4 -> -10f
                    else -> -20f
                }
            }, lowMidDb = List(bars) { -20f }, midDb = List(bars) { -20f },
            highDb = List(bars) { -24f }, rmsDb = List(bars) { -14f }, onsetRate = List(bars) { 4f },
            vocal = List(bars) { 0f }, payoff = List(bars) { 0f }, coreRmsDb = -14f,
            payoffs = listOf(PayoffBar(
                bar = payoffBar, timeMs = payoffMs, kind = payoffKind,
                score = .8f, subRiseDb = 20f, buildTension = .8f)),
        )
        return TrackAnalysisV3(
            trackId = id, durationMs = duration, analysisLevel = AnalysisLevel.FULL, bpm = bpm,
            gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats, audibleEndMs = duration,
            vocalPresence50fps = List((duration / 20).toInt()) { 0f },
            keyCamelot = key, keyConfidence = keyConfidence,
            perBeatSubBassRmsDb = List(beats.size) { -18f },
            energyCurve = List(128) { .75f },
            craft = craft,
            structure = SongStructureV3(
                phrases = downbeats.filterIndexed { index, _ -> index % 8 == 0 }
                    .mapIndexed { index, ms -> PhraseBoundaryV3(ms, index * 8, confidence = .95f) },
                drops = listOf(DropEventV3(payoffMs, barIndex = payoffBar, strength = .9f)),
                sections = listOf(
                    StructureSectionV3(0, payoffMs, type = SectionType.BUILD, energy = .7f, loopable = true),
                    StructureSectionV3(payoffMs, duration, type = SectionType.DROP, energy = .9f),
                ),
            ),
        )
    }

    private fun request(
        out: TrackAnalysisV3 = track("a", 120.0, payoffBar = 90),
        incoming: TrackAnalysisV3 = track("b", 126.0, payoffBar = 20),
    ) = PlannerRequest(1, out, incoming, djLevel = DjLevel.FESTIVAL, positionMs = 20_000,
        preferNoStemVariant = true, mixEnergy = 85)

    private fun doubleDrop(request: PlannerRequest) =
        ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .firstOrNull { it.choreography?.technique == DjTechnique.DOUBLE_DROP }

    @Test fun localTempoAfterTheDropDrivesTheSharedRate() {
        // A runs 0.25% slower after its drop than its stored average: B must match the
        // local tempo (overlapBpm and inRate), or the drums drift ~35ms over 12 bars.
        val base = track("a", 120.0, payoffBar = 90)
        val payoffMs = base.downbeatsMs[90]
        val drifted = base.copy(beatsMs = base.beatsMs.map { b ->
            if (b <= payoffMs) b else payoffMs + ((b - payoffMs) * 1.0025).roundToLong()
        })
        val plan = assertNotNull(doubleDrop(request(out = drifted)))
        val glide = assertNotNull(assertNotNull(plan.choreography).tempoGlide)
        assertTrue(abs(glide.overlapBpm - 120.0 / 1.0025) < .15,
            "shared tempo follows A's local after-drop tempo: ${glide.overlapBpm}")
        assertTrue(abs(glide.incomingRate - (120.0 / 1.0025) / 126.0) < .002,
            "incoming rate follows the local ratio: ${glide.incomingRate}")
    }

    @Test fun clashingKeysPairProducesTheClashStampedShape() {
        val request = request(
            out = track("a", 120.0, payoffBar = 90, key = "8A"),
            incoming = track("b", 126.0, payoffBar = 20, key = "11A"),
        )
        val plan = assertNotNull(doubleDrop(request), "clash-shaped double drop for a clashing verified pair")
        assertEquals(1.0, plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM])
        assertEquals(1.0, plan.recipeParams[ForbiddenFxGuard.DOUBLE_DROP_CLASH_PARAM])
        assertEquals(null, ForbiddenFxGuard.doubleDropRefusal(request, plan))
    }

    @Test fun fittingKeysNeverTakeTheClashStamp() {
        val plan = assertNotNull(doubleDrop(request()))
        assertEquals(null, plan.recipeParams[ForbiddenFxGuard.DOUBLE_DROP_CLASH_PARAM])
    }

    @Test fun clashingKeysNeverTakeTheAlignedShape() {
        // The full (aligned) shape must never run on clashing keys: the clash stamp is
        // what steers the curves, and a clashing pair always carries it.
        val request = request(
            out = track("a", 120.0, payoffBar = 90, key = "8A"),
            incoming = track("b", 126.0, payoffBar = 20, key = "2A"),
        )
        val plan = assertNotNull(doubleDrop(request))
        assertEquals(1.0, plan.recipeParams[ForbiddenFxGuard.DOUBLE_DROP_CLASH_PARAM])
    }

    @Test fun unreadableKeyTakesTheClashShape() {
        val request = request(
            out = track("a", 120.0, payoffBar = 90, key = "8A"),
            incoming = track("b", 126.0, payoffBar = 20, key = ""),
        )
        val plan = assertNotNull(doubleDrop(request), "unreadable key folds the clash-shaped double drop")
        assertEquals(1.0, plan.recipeParams[ForbiddenFxGuard.DOUBLE_DROP_CLASH_PARAM])
        assertEquals(null, ForbiddenFxGuard.doubleDropRefusal(request, plan))
    }

    @Test fun fakeDropClashPairGetsNoDoubleDrop() {
        val request = request(
            out = track("a", 120.0, payoffBar = 90, key = "8A"),
            incoming = track("b", 126.0, payoffBar = 20, key = "11A", breakdown = false),
        )
        assertNull(doubleDrop(request), "no bass breakdown before the drop: no clash double drop either")
    }

    @Test fun verifiedPairProducesTheSharedDropShape() {
        val request = request()
        val outPayoff = 180_000L
        val inPayoff = request.inTrack.downbeatsMs[20]
        val trace = PlanTrace()
        val candidates = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries, trace).candidates
        val plan = assertNotNull(
            candidates.firstOrNull { it.choreography?.technique == DjTechnique.DOUBLE_DROP },
            "true double drop offered for a verified pair; candidates=" +
                "${candidates.map { it.choreography?.technique }} trace=${trace.detail(request)}")
        assertEquals(1.0, plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM])
        // 8 bars of muffled pre-roll + 12 bars of carry-out at A's native bar length (2 s).
        assertEquals(40_000L, plan.overlapDurationMs)
        assertEquals(2_000L, plan.barDurationMs)
        val strike = (plan.swapDownbeatMs - plan.frozenExitMs).toDouble()
        assertEquals(16_000.0, strike, 1.0)
        assertTrue(abs(plan.outgoingAt(strike) - outPayoff) <= 40.0,
            "A drop at strike: ${plan.outgoingAt(strike)}")
        assertTrue(abs(plan.incomingAt(strike) - inPayoff) <= 40.0,
            "B drop at strike: ${plan.incomingAt(strike)} vs $inPayoff")
        assertTrue(abs(plan.frozenExitMs - (outPayoff - 16_000)) <= 100L, "exit ${plan.frozenExitMs}")
        val expectedCue = inPayoff - (16_000.0 * 120.0 / 126.0).roundToLong()
        assertTrue(abs(plan.frozenEntryMs - expectedCue) <= 100L,
            "cue ${plan.frozenEntryMs} vs $expectedCue")
        val move = assertNotNull(plan.choreography)
        val glide = assertNotNull(move.tempoGlide)
        assertEquals(1.0, glide.outgoingRate, 1e-9)
        assertEquals(120.0 / 126.0, glide.incomingRate, 1e-9)
        assertEquals(24.0, glide.settleSeconds, 1e-6)
        assertEquals(1.0, move.outgoingRate, 1e-9)
        assertEquals(120.0 / 126.0, move.incomingRate, 1e-9)
        assertNotNull(ForbiddenFxGuard.guardPlan(request, plan))
    }

    @Test fun unverifiedPairsGetNoDoubleDropButKeepOtherMoves() {
        val verified = request()
        val wide = request(incoming = track("b", 140.0, payoffBar = 20))
        assertNull(doubleDrop(wide), "tempo gap beyond 6% folds no true double drop")
        val clashing = request(incoming = track("b", 126.0, payoffBar = 20, key = "2A"))
        // A confident key clash takes the clash shape instead of the aligned one.
        val clashPlan = assertNotNull(doubleDrop(clashing), "key clash folds the clash-shaped double drop")
        assertEquals(1.0, clashPlan.recipeParams[ForbiddenFxGuard.DOUBLE_DROP_CLASH_PARAM])
        val noBreakdown = request(incoming = track("b", 126.0, payoffBar = 20, breakdown = false))
        assertNull(doubleDrop(noBreakdown), "no bass breakdown before the drop: no true double drop")
        // A CHORUS_PAYOFF with a bass breakdown counts as a real landing (reach rule).
        val chorus = request(incoming = track("b", 126.0, payoffBar = 20, payoffKind = PayoffKind.CHORUS_PAYOFF))
        assertNotNull(doubleDrop(chorus), "chorus payoff with a sub-bass breakdown verifies")
        for (req in listOf(wide, clashing, noBreakdown)) {
            assertTrue(ClubEnginePlanner.generateCandidates(req, BuiltInRecipeCatalog.entries)
                .candidates.isNotEmpty(), "other moves still serve the pair")
        }
        assertNotNull(doubleDrop(verified))
    }

    @Test fun nonGlideRefusalStillGuardsFrozenLegacyPlans() {
        val request = request()
        val plan = assertNotNull(doubleDrop(request))
        val legacy = plan.copy(choreography = requireNotNull(plan.choreography).copy(tempoGlide = null))
        assertNull(MusicalEventAlignment.nonGlideDoubleDropRefusal(request, legacy, requireTransient = false))
        assertEquals("double-drop-transient-evidence-unavailable",
            MusicalEventAlignment.nonGlideDoubleDropRefusal(request, legacy, requireTransient = true))

        fun measured(lagMs: Double) = legacy.copy(acousticVerification = AcousticVerificationReport(
            gates = AcousticGate.entries.associateWith { true },
            metrics = mapOf("doubleDropStrikeTransientLagMs" to lagMs, "doubleDropStrikeTransientObservations" to 1.0),
            source = AcousticProbeSource.NATIVE_PCM, verdict = AcousticVerdict.PASSED))

        assertNull(MusicalEventAlignment.nonGlideDoubleDropRefusal(request, measured(5.0), requireTransient = true))
        assertEquals("double-drop-transient-misalignment",
            MusicalEventAlignment.nonGlideDoubleDropRefusal(request, measured(35.0), requireTransient = true))
        assertEquals("double-drop-transient-evidence-unavailable",
            MusicalEventAlignment.nonGlideDoubleDropRefusal(request,
                measured(5.0).let { it.copy(acousticVerification = it.acousticVerification!!.copy(source = AcousticProbeSource.ENVELOPE_SIMULATION)) },
                requireTransient = true))
        val offBeat = measured(5.0).copy(recipeParams = plan.recipeParams +
            (MusicalEventAlignment.IN_SOURCE_MS to 13_000.0))
        assertEquals("double-drop-downbeat-landing",
            MusicalEventAlignment.nonGlideDoubleDropRefusal(request, offBeat, requireTransient = true))
    }

    @Test fun chorusPayoffArrivalShiftedOneBarStillWinsAtE100() {
        // P6-1: the musical-arrival resolution can sit a bar after the stored chorus
        // payoff; the stamped drop must still be credited (and win) at e100.
        val incomingBase = track("b", 126.0, payoffBar = 20, payoffKind = PayoffKind.CHORUS_PAYOFF)
        val barMs = (4 * 60_000.0 / 126.0).roundToLong()
        val shifted = incomingBase.copy(structure = incomingBase.structure!!.copy(
            drops = listOf(DropEventV3(incomingBase.downbeatsMs[20] + barMs, barIndex = 21, strength = .9f)),
            sections = listOf(
                StructureSectionV3(0, incomingBase.downbeatsMs[20] + barMs, type = SectionType.BUILD, energy = .7f, loopable = true),
                StructureSectionV3(incomingBase.downbeatsMs[20] + barMs, incomingBase.durationMs, type = SectionType.DROP, energy = .9f),
            ),
        ))
        val req = request(incoming = shifted)
        val candidates = ClubEnginePlanner.generateCandidates(req, BuiltInRecipeCatalog.entries).candidates
        assertNotNull(candidates.firstOrNull { it.choreography?.technique == DjTechnique.DOUBLE_DROP },
            "stamped candidate exists for the shifted chorus payoff")
        val winner: TransitionPlanV1? = MaestroJointRanker.rankWithEvidence(
            req.copy(mixEnergy = 100, transitionsSinceLastAbrupt = 99), candidates, 1
        )?.plans?.singleOrNull()
        assertEquals(DjTechnique.DOUBLE_DROP, winner?.choreography?.technique,
            "stamped drop wins at e100 despite the one-bar arrival shift")
    }

    @Test fun recentDoubleDropYieldsToTheLongBlend() {
        // P6-2/P4: with a DOUBLE_DROP just played, the stamped plan is held back
        // before craftOrder and the long blend takes the slot (not a short blend).
        val req = request()
        val candidates = ClubEnginePlanner.generateCandidates(req, BuiltInRecipeCatalog.entries).candidates
        assertNotNull(candidates.firstOrNull { it.choreography?.technique == DjTechnique.DOUBLE_DROP })
        val spaced = req.copy(mixEnergy = 70, transitionsSinceLastAbrupt = 99,
            recentTechniques = listOf(DjTechnique.DOUBLE_DROP))
        val winner: TransitionPlanV1? = MaestroJointRanker.rankWithEvidence(spaced, candidates, 1)?.plans?.singleOrNull()
        assertNotNull(winner)
        assertTrue(winner.choreography?.technique != DjTechnique.DOUBLE_DROP,
            "recent double drop is spaced out, got ${winner.choreography?.technique}")
        assertTrue(winner.overlapDurationMs >= 24_000L,
            "the long blend takes the slot (>=12 bars overlap), got ${winner.overlapDurationMs} ms")
    }

    @Test fun doubleDropSpacingCountsMixesNotOnlyTricks() {
        // The app records recipe ids only, and an ordinary blend is "S2". Blends must use up the spacing too:
        // before this, one double drop held back the next until it left the 12-entry history.
        val req = request().copy(mixEnergy = 70, transitionsSinceLastAbrupt = 99)
        val candidates = ClubEnginePlanner.generateCandidates(req, BuiltInRecipeCatalog.entries).candidates
        fun winner(history: List<String>) = MaestroJointRanker.rankWithEvidence(
            req.copy(recentRecipeIds = history), candidates, 1)?.plans?.singleOrNull()?.choreography?.technique
        assertEquals(DjTechnique.DOUBLE_DROP, winner(List(6) { "S2" }))
        assertTrue(winner(listOf("F8", "S2")) != DjTechnique.DOUBLE_DROP, "one blend later is still too soon")
        assertEquals(DjTechnique.DOUBLE_DROP, winner(listOf("F8") + List(6) { "S2" }), "six blends later it may play")
    }

    @Test fun verifiedIncomingDropWithLateCueIsAdmittedAtFestival() {
        // P6-3: an incoming verified drop whose cue lands in the 36-64s band (the
        // s08>tiwycf 47441ms shape) is admitted at Festival under the stamped shape.
        val req = request(incoming = track("b", 126.0, payoffBar = 33))
        val plan = assertNotNull(doubleDrop(req), "late-cue verified drop folds a stamped double drop")
        assertTrue(plan.frozenEntryMs in 36_000L..64_000L,
            "cue in the admitted band: ${plan.frozenEntryMs}")
        assertEquals(1.0, plan.recipeParams[ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM])
    }

    /** Owner, 29 Dec: AUTO never offered a double drop that slider 100 played. The slider weighs it, it does not hide it. */
    @Test fun theSameVerifiedLateDropIsFoundAtAnyClubEnergy() {
        val at = { level: DjLevel, energy: Int ->
            doubleDrop(request(incoming = track("b", 126.0, payoffBar = 33)).copy(djLevel = level, mixEnergy = energy))
        }
        val festival = assertNotNull(at(DjLevel.FESTIVAL, 100))
        for (energy in listOf(45, 57, 66)) {
            val club = assertNotNull(at(DjLevel.CLUB, energy), "energy $energy: the verified drop is not even considered")
            assertEquals(festival.frozenExitMs to festival.frozenEntryMs, club.frozenExitMs to club.frozenEntryMs)
        }
        assertEquals(null, at(DjLevel.SUBTLE, 20), "a calm set keeps the ordinary opening window")
        // Both drops land, but A's beats then sit half a tenth of a second off: not a mix AUTO should reach for.
        val late = track("a", 120.0, payoffBar = 90).let { a ->
            a.copy(beatsMs = a.beatsMs.map { if (it > a.downbeatsMs[90] + 1_000) it + 50 else it }) }
        assertEquals(null, doubleDrop(request(out = late, incoming = track("b", 126.0, payoffBar = 33))
            .copy(djLevel = DjLevel.CLUB, mixEnergy = 60)), "beats 50 ms apart")
    }
}
