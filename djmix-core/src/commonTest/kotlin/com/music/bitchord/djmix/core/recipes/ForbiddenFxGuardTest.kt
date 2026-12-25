package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.GateFxParams
import com.music.bitchord.djmix.core.contracts.ScriptFxParams
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.DropEventV3
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.HookLoop
import com.music.bitchord.djmix.core.contracts.PayoffBar
import com.music.bitchord.djmix.core.contracts.PayoffKind
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.Vc108Choreography
import com.music.bitchord.djmix.core.contracts.Vc109LaneKind
import com.music.bitchord.djmix.core.planner.AutoOutroExtender
import com.music.bitchord.djmix.core.planner.BuiltInRecipeCatalog
import com.music.bitchord.djmix.core.planner.ClubEnginePlanner
import com.music.bitchord.djmix.core.planner.CraftAnchors
import com.music.bitchord.djmix.core.planner.CraftPlanner
import com.music.bitchord.djmix.core.planner.PlannerRequest
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import com.music.bitchord.djmix.core.planner.maestro.SessionPacer
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Craft Step 4 firewalls: gated echo, bold-move pacing, muffle-and-drop, earned risers/flangers, closed loops. */
class ForbiddenFxGuardTest {

    private fun craft(
        bars: Int = 32,
        phraseOffset: Int = 0,
        rmsDb: List<Float> = List(bars) { -14f },
        onsetRate: List<Float> = List(bars) { 4f },
        payoffs: List<PayoffBar> = emptyList(),
        loops: List<HookLoop> = emptyList(),
        percussive: Float = .8f,
    ) = CraftFeaturesV1(
        barStartMs = List(bars) { it * 2_000L }, endMs = bars * 2_000L,
        phraseOffset = phraseOffset, phraseOffset8 = phraseOffset, phraseConfidence = 1f,
        subDb = List(bars) { -20f }, lowMidDb = List(bars) { -20f },
        midDb = List(bars) { -20f }, highDb = List(bars) { -24f },
        rmsDb = rmsDb, onsetRate = onsetRate, vocal = List(bars) { 0f }, payoff = List(bars) { 0f },
        coreRmsDb = -14f, payoffs = payoffs, loops = loops, percussive = percussive,
    )

    private fun track(
        id: String,
        bpm: Double = 120.0,
        durationMs: Long = 128_000L,
        craft: CraftFeaturesV1? = null,
        sections: List<StructureSectionV3> = listOf(
            StructureSectionV3(0, durationMs, type = SectionType.INSTRUMENTAL, energy = .8f, loopable = true),
        ),
        drops: List<DropEventV3> = emptyList(),
        vocal: (Long) -> Float = { 0f },
    ): TrackAnalysisV3 {
        val beatMs = 60_000.0 / bpm
        val beats = (0 until (durationMs / beatMs).toInt()).map { (it * beatMs).roundToLong() }
        val downbeats = beats.filterIndexed { index, _ -> index % 4 == 0 }
        return TrackAnalysisV3(
            trackId = id, durationMs = durationMs, analysisLevel = AnalysisLevel.FULL, bpm = bpm,
            gridConfidence = .95f, beatsMs = beats, downbeatsMs = downbeats,
            vocalPresence50fps = List((durationMs / 20).toInt()) { i -> vocal(i * 20L) },
            energyCurve = List(128) { .7f }, structure = SongStructureV3(
                sections = sections,
                phrases = downbeats.filterIndexed { index, _ -> index % 8 == 0 }
                    .mapIndexed { index, ms -> PhraseBoundaryV3(ms, index * 8) },
                drops = drops,
            ),
            keyCamelot = "8A", keyConfidence = .9f, craft = craft,
        )
    }

    private fun plan(
        technique: DjTechnique,
        recipeId: String = technique.trueDjRecipeId,
        level: DjLevel = DjLevel.CLUB,
        recipeParams: Map<String, Double> = mapOf("clubEngine" to 1.0),
        craft: CraftBlend? = null,
        overlapMs: Long = 16_000,
        swapMs: Long = 8_000,
        exitMs: Long = 60_000,
        entryMs: Long = 0,
        loopStartSec: Double? = null,
        loopEndSec: Double? = null,
    ) = TransitionPlanV1(
        planId = "test-${technique.name}", generation = 1, outTrackId = "a", inTrackId = "b",
        djLevel = level, geometry = TransitionGeometry.STRAIGHT,
        frozenExitMs = exitMs, frozenEntryMs = entryMs, swapDownbeatMs = exitMs + swapMs,
        overlapDurationMs = overlapMs, barDurationMs = 2_000,
        recipeId = recipeId, recipeName = technique.displayName, recipeParams = recipeParams,
        choreography = Vc108Choreography(
            technique, beatMatched = true, nativeDrop = technique == DjTechnique.DUB_ECHO_FREEZE,
            craft = craft, outgoingLoopStartSec = loopStartSec, outgoingLoopEndSec = loopEndSec,
            outgoingLoopStartMixSec = loopStartSec?.let { 0.0 },
            outgoingLoopReleaseMixSec = loopEndSec?.let { 0.0 },
        ),
    )

    private fun echoFacts(
        level: DjLevel? = DjLevel.CLUB,
        tempoGapPct: Double = 12.0,
        hasBeatSteadyOutro: Boolean = true,
        finalSecondVocalPeak: Float = .10f,
        echoFeedback: Float = .50f,
        echoLowPassHz: Float = 2_500f,
        tailDecaySec: Double = 2.0,
        landsOnBeatOne: Boolean = true,
        bassClash: Boolean = false,
        bSilentBarsUnderEcho: Double = .5,
        previousTransitionWasEcho: Boolean = false,
    ) = ForbiddenFxGuard.EchoOutFacts(
        level, tempoGapPct, hasBeatSteadyOutro, finalSecondVocalPeak, echoFeedback, echoLowPassHz,
        tailDecaySec, landsOnBeatOne, bassClash, bSilentBarsUnderEcho, previousTransitionWasEcho,
    )

    // ---- Rule 2: tier -------------------------------------------------------------------------

    @Test fun s4IsClubAndAboveOnlyWhileGlobalBansStayUniversal() {
        for (level in DjLevel.entries) {
            for (banned in listOf("F2", "F7", "F9")) {
                assertNotNull(ForbiddenFxGuard.modeRefusal(level, banned), "$level/$banned")
            }
            assertNull(ForbiddenFxGuard.modeRefusal(level, "S2"))
            assertNull(ForbiddenFxGuard.modeRefusal(level, "C2"))
        }
        assertEquals("forbidden_hard_echo_out:S4", ForbiddenFxGuard.modeRefusal(DjLevel.SUBTLE, "S4"))
        assertNotNull(ForbiddenFxGuard.modeRefusal(null, "S4"))
        assertNull(ForbiddenFxGuard.modeRefusal(DjLevel.CLUB, "S4"))
        assertNull(ForbiddenFxGuard.modeRefusal(DjLevel.FESTIVAL, "S4"))
        assertFalse(ForbiddenFxGuard.echoTierAllowed(DjLevel.SUBTLE))
        assertTrue(ForbiddenFxGuard.echoTierAllowed(DjLevel.CLUB))
        assertTrue(ForbiddenFxGuard.echoTierAllowed(DjLevel.FESTIVAL))
        assertFalse(ForbiddenFxGuard.echoTierAllowed(null))
    }

    // ---- Rule 1: gated echo-out ---------------------------------------------------------------

    @Test fun echoOutIsLegalWhenAllFourPreconditionsPass() {
        assertNull(ForbiddenFxGuard.echoRefusal(echoFacts()))
        assertNull(ForbiddenFxGuard.echoRefusal(echoFacts(tempoGapPct = 2.0, hasBeatSteadyOutro = false)))
        assertNull(ForbiddenFxGuard.echoRefusal(echoFacts(echoFeedback = .40f, echoLowPassHz = 6_000f, tailDecaySec = 2.5)))
        assertNull(ForbiddenFxGuard.echoRefusal(echoFacts(echoFeedback = .55f, tailDecaySec = 3.0)))
        assertNull(ForbiddenFxGuard.echoRefusal(echoFacts(bSilentBarsUnderEcho = 1.0)))
    }

    @Test fun echoOutBansEveryBadForm() {
        assertEquals("forbidden_hard_echo_out:S4", ForbiddenFxGuard.echoRefusal(echoFacts(level = DjLevel.SUBTLE)))
        assertEquals("forbidden_hard_echo_out:S4", ForbiddenFxGuard.echoRefusal(echoFacts(level = null)))
        assertEquals("forbidden_echo_consecutive", ForbiddenFxGuard.echoRefusal(echoFacts(previousTransitionWasEcho = true)))
        assertEquals("forbidden_echo_bridge", ForbiddenFxGuard.echoRefusal(echoFacts(bSilentBarsUnderEcho = 1.01)))
        assertEquals("forbidden_echo_no_wide_gap_or_steady_outro",
            ForbiddenFxGuard.echoRefusal(echoFacts(tempoGapPct = 10.0, hasBeatSteadyOutro = true)))
        assertEquals("forbidden_echo_no_wide_gap_or_steady_outro",
            ForbiddenFxGuard.echoRefusal(echoFacts(tempoGapPct = 4.0, hasBeatSteadyOutro = true)))
        assertEquals("forbidden_echo_vocal_active", ForbiddenFxGuard.echoRefusal(echoFacts(finalSecondVocalPeak = .25f)))
        assertEquals("forbidden_echo_vocal_active", ForbiddenFxGuard.echoRefusal(echoFacts(finalSecondVocalPeak = .80f)))
        assertEquals("forbidden_echo_undamped_tail", ForbiddenFxGuard.echoRefusal(echoFacts(echoFeedback = .56f)))
        assertEquals("forbidden_echo_undamped_tail",
            ForbiddenFxGuard.echoRefusal(echoFacts(echoFeedback = .50f, echoLowPassHz = 3_000f, tailDecaySec = 3.1)))
        assertEquals("forbidden_echo_not_beat_one", ForbiddenFxGuard.echoRefusal(echoFacts(landsOnBeatOne = false)))
        assertEquals("forbidden_echo_bass_clash", ForbiddenFxGuard.echoRefusal(echoFacts(bassClash = true)))
    }

    @Test fun echoHelpersMeasureOutroVocalBeatOneAndDamping() {
        assertTrue(ForbiddenFxGuard.echoTailDamped(.55f, 2_800f, 3.0))
        assertFalse(ForbiddenFxGuard.echoTailDamped(.56f, 2_800f, 2.0))
        assertFalse(ForbiddenFxGuard.echoTailDamped(.50f, 2_801f, 3.1))
        assertTrue(ForbiddenFxGuard.echoTailDamped(.50f, 2_801f, 2.9))

        assertTrue(ForbiddenFxGuard.hasBeatSteadyOutro(track("a", craft = craft())))
        val faded = craft().copy(
            rmsDb = List(32) { if (it >= 28) -30f else -14f },
            onsetRate = List(32) { if (it >= 28) 0f else 4f },
        )
        assertFalse(ForbiddenFxGuard.hasBeatSteadyOutro(track("a", craft = faded)))

        val loudOutro = listOf(
            StructureSectionV3(0, 32_000, type = SectionType.CHORUS, energy = .8f),
            StructureSectionV3(32_000, 128_000, type = SectionType.OUTRO, energy = .85f),
        )
        val quietOutro = listOf(
            StructureSectionV3(0, 32_000, type = SectionType.CHORUS, energy = .8f),
            StructureSectionV3(32_000, 128_000, type = SectionType.OUTRO, energy = .50f),
        )
        assertTrue(ForbiddenFxGuard.hasBeatSteadyOutro(track("a", sections = loudOutro)))
        assertFalse(ForbiddenFxGuard.hasBeatSteadyOutro(track("a", sections = quietOutro)))

        val vocalTrack = track("a", vocal = { ms -> if (ms in 68_000L..70_000L) .5f else 0f })
        assertEquals(.5f, ForbiddenFxGuard.finalSecondVocalPeak(vocalTrack, 70_000L), 1e-6f)
        assertEquals(0f, ForbiddenFxGuard.finalSecondVocalPeak(vocalTrack, 68_000L), 1e-6f)

        val incoming = track("b", bpm = 120.0)
        assertTrue(ForbiddenFxGuard.landsOnBeatOne(incoming, 4_000L))
        assertTrue(ForbiddenFxGuard.landsOnBeatOne(incoming, 0L))
        assertFalse(ForbiddenFxGuard.landsOnBeatOne(incoming, 3_000L))
    }

    @Test fun echoPlanGateApprovesDampedEchoAndRefusesBadOrConsecutivePlans() {
        val faded = craft().copy(
            rmsDb = List(32) { if (it >= 28) -30f else -14f },
            onsetRate = List(32) { if (it >= 28) 0f else 4f },
        )
        val out = track("a", bpm = 120.0, craft = faded, vocal = { 0f })
        val incoming = track("b", bpm = 120.0)
        val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 20_000, preferNoStemVariant = true)
        val echoPlan = plan(DjTechnique.DUB_ECHO_FREEZE, recipeId = "C2")
        val approved = assertNotNull(ForbiddenFxGuard.guardPlan(request, echoPlan))
        assertEquals(1.0, approved.recipeParams[ForbiddenFxGuard.ECHO_GUARD_APPROVED_PARAM])
        assertTrue(approved.recipeParams.getValue(ForbiddenFxGuard.ECHO_FEEDBACK_PARAM) <= ForbiddenFxGuard.ECHO_MAX_FEEDBACK.toDouble())

        assertNull(ForbiddenFxGuard.guardPlan(request.copy(djLevel = DjLevel.SUBTLE), echoPlan.copy(djLevel = DjLevel.SUBTLE)))
        assertNull(ForbiddenFxGuard.guardPlan(request.copy(recentTechniques = listOf(DjTechnique.DUB_ECHO_FREEZE)), echoPlan))
        assertNull(ForbiddenFxGuard.guardPlan(request.copy(recentRecipeIds = listOf("S4")), echoPlan))
        val sungOut = out.copy(vocalPresence50fps = List((out.durationMs / 20).toInt()) { i ->
            if (i * 20L in 75_000L..76_000L) .6f else 0f
        })
        assertNull(ForbiddenFxGuard.guardPlan(request.copy(outTrack = sungOut), echoPlan))
        val steadyOut = out.copy(craft = craft())
        assertNull(ForbiddenFxGuard.guardPlan(request.copy(outTrack = steadyOut), echoPlan))
    }

    @Test fun plannerOffersGatedEchoOnlyAtClubAndAboveAndNotConsecutively() {
        val out = track("a", bpm = 120.0)
        val incoming = track("b", bpm = 134.0, drops = listOf(DropEventV3(32_000), DropEventV3(64_000)))
        val base = PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 20_000, preferNoStemVariant = true)
        val club = ClubEnginePlanner.generateCandidates(base, BuiltInRecipeCatalog.entries).candidates
        val echo = club.firstOrNull { it.choreography?.technique == DjTechnique.DUB_ECHO_FREEZE }
        assertNotNull(echo, "gated echo should be offered at CLUB when preconditions pass")
        assertEquals(1.0, echo.recipeParams[ForbiddenFxGuard.ECHO_GUARD_APPROVED_PARAM])

        val subtle = ClubEnginePlanner.generateCandidates(base.copy(djLevel = DjLevel.SUBTLE), BuiltInRecipeCatalog.entries).candidates
        assertTrue(subtle.none { it.choreography?.technique == DjTechnique.DUB_ECHO_FREEZE }, "SUBTLE blocks S4 echo")

        val consecutive = ClubEnginePlanner.generateCandidates(
            base.copy(recentTechniques = listOf(DjTechnique.DUB_ECHO_FREEZE)), BuiltInRecipeCatalog.entries,
        ).candidates
        assertTrue(consecutive.none { it.choreography?.technique == DjTechnique.DUB_ECHO_FREEZE }, "echo cannot land consecutively")

        val afterS4 = ClubEnginePlanner.generateCandidates(
            base.copy(recentRecipeIds = listOf("S4")), BuiltInRecipeCatalog.entries,
        ).candidates
        assertTrue(afterS4.none { it.choreography?.technique == DjTechnique.DUB_ECHO_FREEZE }, "S4 counts as echo history")
    }

    @Test fun s4RecipeCompilationRequiresPlanningApproval() {
        val unapproved = plan(DjTechnique.DUB_ECHO_FREEZE, recipeId = "S4", level = DjLevel.CLUB)
        assertEquals("forbidden_hard_echo_out:S4", ForbiddenFxGuard.s4CompileRefusal(unapproved, "S4"))
        assertEquals("forbidden_hard_echo_out:S4", ForbiddenFxGuard.s4CompileRefusal(
            unapproved.copy(djLevel = DjLevel.SUBTLE), "S4"))
        val approved = unapproved.copy(recipeParams = unapproved.recipeParams +
            (ForbiddenFxGuard.ECHO_GUARD_APPROVED_PARAM to 1.0))
        assertNull(ForbiddenFxGuard.s4CompileRefusal(approved, "S4"))
        assertNull(ForbiddenFxGuard.s4CompileRefusal(unapproved, "S2"))
    }

    // ---- Rule 3: bold-move pacing --------------------------------------------------------------

    @Test fun sessionPacerCountsEchoAsBoldAndBlocksConsecutiveEcho() {
        assertTrue(SessionPacer.isBold(DjTechnique.DUB_ECHO_FREEZE))
        assertFalse(SessionPacer.isBold(DjTechnique.PHRASE_BLEND))
        assertTrue(SessionPacer.isBold("S4"))
        assertTrue(SessionPacer.isBold("C2"))
        assertFalse(SessionPacer.isBold("S2"))

        val out = track("a")
        val base = PlannerRequest(1, out, track("b"), djLevel = DjLevel.CLUB, positionMs = 0)
        assertTrue(SessionPacer.lastTransitionWasEcho(base.copy(recentTechniques = listOf(DjTechnique.DUB_ECHO_FREEZE))))
        assertTrue(SessionPacer.lastTransitionWasEcho(base.copy(recentRecipeIds = listOf("S4"))))
        assertTrue(SessionPacer.lastTransitionWasEcho(base.copy(recentRecipeIds = listOf("C2"))))
        assertFalse(SessionPacer.lastTransitionWasEcho(base.copy(recentTechniques = listOf(DjTechnique.PHRASE_BLEND))))

        val recentEcho = base.copy(recentTechniques = listOf(DjTechnique.DUB_ECHO_FREEZE))
        assertTrue(SessionPacer.boldOnCooldown(recentEcho, DjTechnique.DUB_ECHO_FREEZE))
        assertFalse(SessionPacer.boldOnCooldown(recentEcho, DjTechnique.SPLIT_MID_SWEEP))
        assertTrue(SessionPacer.boldOnCooldown(base.copy(recentRecipeIds = listOf("S4")), DjTechnique.DUB_ECHO_FREEZE))
        assertFalse(SessionPacer.boldOnCooldown(base.copy(recentTechniques = listOf(DjTechnique.PHRASE_BLEND)),
            DjTechnique.DUB_ECHO_FREEZE))
        assertTrue(DjTechnique.DUB_ECHO_FREEZE in SessionPacer.recentTricks(recentEcho))
    }

    // ---- Rule 4: muffle-and-drop ---------------------------------------------------------------

    @Test fun muffleAndDropBansOnlyMuffledAWithAbsentOrQuietB() {
        fun sample(lpf: Float?, bGain: Float) = listOf(ForbiddenFxGuard.MuffleSample(lpf, bGain))
        assertNull(ForbiddenFxGuard.muffleAndDropRefusal(sample(1_500f, .50f)))
        assertNull(ForbiddenFxGuard.muffleAndDropRefusal(sample(1_500f, .20f)))
        assertNull(ForbiddenFxGuard.muffleAndDropRefusal(sample(2_500f, .05f)))
        assertNull(ForbiddenFxGuard.muffleAndDropRefusal(sample(null, 0f)))
        assertEquals("forbidden_muffle_and_drop", ForbiddenFxGuard.muffleAndDropRefusal(sample(1_500f, .19f)))
        assertEquals("forbidden_muffle_and_drop", ForbiddenFxGuard.muffleAndDropRefusal(sample(1_999f, 0f)))
        assertEquals("forbidden_muffle_and_drop", ForbiddenFxGuard.muffleAndDropRefusal(listOf(
            ForbiddenFxGuard.MuffleSample(2_500f, .80f),
            ForbiddenFxGuard.MuffleSample(1_200f, .10f),
        )))
    }

    @Test fun muffleAndDropPlanCheckAllowsMufflingUnderAudibleB() {
        val marriedPlan = plan(DjTechnique.PHRASE_BLEND, recipeId = "S2",
            craft = CraftBlend(CraftMove.MARRIED, 4, 4), overlapMs = 16_000, swapMs = 8_000)
        assertNull(ForbiddenFxGuard.muffleAndDropRefusal(marriedPlan, marriedPlan.choreography))
        val hookPlan = plan(DjTechnique.PHRASE_BLEND, recipeId = "S2",
            craft = CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0), overlapMs = 16_000, swapMs = 16_000)
        assertNull(ForbiddenFxGuard.muffleAndDropRefusal(hookPlan, hookPlan.choreography))
    }

    // ---- Rule 5: risers and Deck A flanger only on a real drop ---------------------------------

    @Test fun realDropRequiresVerifiedDropPayoffAtTheLanding() {
        val drop = PayoffBar(bar = 4, timeMs = 8_000, kind = PayoffKind.DROP, score = .70f, subRiseDb = 8f, buildTension = .8f)
        val chorus = PayoffBar(bar = 4, timeMs = 8_000, kind = PayoffKind.CHORUS_PAYOFF, score = .95f, subRiseDb = 8f, buildTension = .8f)
        val weak = drop.copy(score = .69f)
        val later = drop.copy(timeMs = 10_000)

        assertTrue(ForbiddenFxGuard.hasRealDrop(track("b", craft = craft(payoffs = listOf(drop))), 8_000L))
        assertFalse(ForbiddenFxGuard.hasRealDrop(track("b", craft = craft(payoffs = listOf(chorus))), 8_000L))
        assertFalse(ForbiddenFxGuard.hasRealDrop(track("b", craft = craft(payoffs = listOf(weak))), 8_000L))
        assertFalse(ForbiddenFxGuard.hasRealDrop(track("b", craft = craft(payoffs = listOf(later))), 8_000L))

        assertTrue(ForbiddenFxGuard.hasRealDrop(track("b", drops = listOf(DropEventV3(8_000, strength = .9f))), 8_000L))
        assertFalse(ForbiddenFxGuard.hasRealDrop(track("b", drops = listOf(DropEventV3(8_000, strength = .5f))), 8_000L))
        assertFalse(ForbiddenFxGuard.hasRealDrop(track("b"), 8_000L))
    }

    @Test fun risersAndFlangerRefusalsGateGoodAndBadForms() {
        val dropTrack = track("b", craft = craft(payoffs = listOf(
            PayoffBar(bar = 4, timeMs = 8_000, kind = PayoffKind.DROP, score = .80f, subRiseDb = 8f, buildTension = .8f),
        )))
        val noDropTrack = track("b", craft = craft())
        for (technique in listOf(DjTechnique.RISER_BUILD_DROP, DjTechnique.HARMONIC_RISER)) {
            assertNull(ForbiddenFxGuard.riserRefusal(dropTrack, 8_000L, technique))
            assertEquals("forbidden_unearned_riser:${technique.name}",
                ForbiddenFxGuard.riserRefusal(noDropTrack, 8_000L, technique))
        }
        assertNull(ForbiddenFxGuard.riserRefusal(noDropTrack, 8_000L, DjTechnique.DROP_SWAP))
        assertNull(ForbiddenFxGuard.flangerRefusal(dropTrack, 8_000L))
        assertEquals("forbidden_unearned_flanger", ForbiddenFxGuard.flangerRefusal(noDropTrack, 8_000L))
    }

    @Test fun payoffScoreReadsTheStrongestDropAtTheLandingWithinEightyMs() {
        val strong = PayoffBar(bar = 4, timeMs = 8_000, kind = PayoffKind.DROP, score = .86f, subRiseDb = 8f, buildTension = .8f)
        val weak = strong.copy(score = .71f)
        val chorus = strong.copy(kind = PayoffKind.CHORUS_PAYOFF, score = .95f)
        val track = track("b", craft = craft(payoffs = listOf(weak, chorus, strong)))
        assertEquals(.86f, ForbiddenFxGuard.payoffScore(track, 8_000L))
        assertEquals(.86f, ForbiddenFxGuard.payoffScore(track, 7_920L))
        assertEquals(.86f, ForbiddenFxGuard.payoffScore(track, 8_080L))
        assertEquals(0f, ForbiddenFxGuard.payoffScore(track, 8_081L))
        assertEquals(0f, ForbiddenFxGuard.payoffScore(track, 10_000L))

        val weakTrack = track("b", craft = craft(payoffs = listOf(strong.copy(score = .69f))))
        assertEquals(.69f, ForbiddenFxGuard.payoffScore(weakTrack, 8_000L))
        assertEquals(0f, ForbiddenFxGuard.payoffScore(track("b", craft = craft()), 8_000L))

        // Without craft features the measured structure drop carries the score.
        val rawTrack = track("b", drops = listOf(DropEventV3(8_000, strength = .9f)))
        assertEquals(.9f, ForbiddenFxGuard.payoffScore(rawTrack, 8_000L))

        // realDrops lists only threshold drops, strongest first.
        val two = track("b", craft = craft(payoffs = listOf(
            weak, strong.copy(timeMs = 20_000, bar = 10), strong.copy(score = .69f, timeMs = 30_000, bar = 15),
        )))
        assertEquals(listOf(20_000L to .86f, 8_000L to .71f), ForbiddenFxGuard.realDrops(two))
        assertTrue(ForbiddenFxGuard.realDrops(track("b", craft = craft())).isEmpty())
    }

    @Test fun dropMovesRefuseAbsentRealDropAndUseTheFrozenLanding() {
        val dropTrack = track("b", bpm = 120.0, craft = craft(payoffs = listOf(
            PayoffBar(bar = 4, timeMs = 8_000, kind = PayoffKind.DROP, score = .80f, subRiseDb = 8f, buildTension = .8f),
        )))
        val noDropTrack = track("b", bpm = 120.0, craft = craft())
        for (technique in ForbiddenFxGuard.PAYOFF_GATED_TECHNIQUES) {
            assertNull(ForbiddenFxGuard.dropMoveRefusal(dropTrack, 8_000L, technique), technique.name)
            assertNotNull(ForbiddenFxGuard.dropMoveRefusal(noDropTrack, 8_000L, technique), technique.name)
            assertNotNull(ForbiddenFxGuard.dropMoveRefusal(dropTrack, 20_000L, technique), technique.name)
        }
        assertEquals("forbidden_unearned_drop_swap",
            ForbiddenFxGuard.dropMoveRefusal(noDropTrack, 8_000L, DjTechnique.DROP_SWAP))
        assertNull(ForbiddenFxGuard.dropMoveRefusal(noDropTrack, 8_000L, DjTechnique.DOUBLE_DROP))

        val out = track("a", bpm = 120.0)
        val request = PlannerRequest(1, out, dropTrack, djLevel = DjLevel.FESTIVAL, positionMs = 0, preferNoStemVariant = true)
        val swap = plan(DjTechnique.DROP_SWAP, recipeId = "F1")
        assertNull(ForbiddenFxGuard.guardPlan(request.copy(inTrack = noDropTrack), swap))
        assertNotNull(ForbiddenFxGuard.guardPlan(request, swap))

        // The played clock lands 85 ms past the drop, but the frozen strike event is on it.
        val frozen = swap.copy(frozenEntryMs = 85, recipeParams = swap.recipeParams +
            (com.music.bitchord.djmix.core.planner.MusicalEventAlignment.IN_SOURCE_MS to 8_000.0))
        assertEquals(8_000L, ForbiddenFxGuard.planLandingMs(request, frozen))
        assertNotNull(ForbiddenFxGuard.guardPlan(request, frozen))
        val unfrozen = swap.copy(frozenEntryMs = 85)
        assertNull(ForbiddenFxGuard.guardPlan(request, unfrozen))
    }

    @Test fun gatedDropMovesSearchAndLandOnReachableRealDropsOnly() {
        val incoming = track(
            "b", bpm = 120.0,
            craft = craft(bars = 64, payoffs = listOf(
                PayoffBar(bar = 16, timeMs = 32_000, kind = PayoffKind.DROP, score = .86f, subRiseDb = 8f, buildTension = .8f),
            )),
            drops = listOf(DropEventV3(16_000, strength = .9f), DropEventV3(32_000, strength = .9f)),
        )
        val request = PlannerRequest(1, track("a", bpm = 120.0), incoming,
            djLevel = DjLevel.CLUB, positionMs = 20_000, preferNoStemVariant = true)
        val candidates = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
        val gated = candidates.filter { it.choreography?.technique in ForbiddenFxGuard.PAYOFF_GATED_TECHNIQUES }
        assertTrue(gated.isNotEmpty(),
            "earned drop moves offered: ${candidates.map { it.choreography?.technique }}")
        for (plan in gated) {
            val landing = (plan.recipeParams[com.music.bitchord.djmix.core.planner.MusicalEventAlignment.IN_SOURCE_MS]
                ?: error("generated plan carries its frozen strike")).roundToLong()
            assertTrue(kotlin.math.abs(landing - 32_000L) <= 80L,
                "${plan.choreography?.technique} lands on the real drop, not an earlier arrival: $landing")
            assertTrue(ForbiddenFxGuard.payoffScore(incoming, landing) >= ForbiddenFxGuard.REAL_DROP_MIN_SCORE)
        }
    }

    @Test fun gatedDropMovesNeverFireWithoutARealDrop() {
        val incoming = track(
            "b", bpm = 120.0,
            craft = craft(bars = 64, payoffs = listOf(
                PayoffBar(bar = 16, timeMs = 32_000, kind = PayoffKind.DROP, score = .56f, subRiseDb = 8f, buildTension = .8f),
                PayoffBar(bar = 24, timeMs = 48_000, kind = PayoffKind.CHORUS_PAYOFF, score = .95f, subRiseDb = 8f, buildTension = .8f),
            )),
            drops = listOf(DropEventV3(16_000, strength = .9f), DropEventV3(32_000, strength = .9f)),
        )
        val request = PlannerRequest(1, track("a", bpm = 120.0), incoming,
            djLevel = DjLevel.CLUB, positionMs = 20_000, preferNoStemVariant = true)
        val candidates = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
        assertTrue(candidates.isNotEmpty(), "other moves still planned")
        assertTrue(candidates.none { it.choreography?.technique in ForbiddenFxGuard.PAYOFF_GATED_TECHNIQUES },
            "no drop move fires without a real B drop: ${candidates.map { it.choreography?.technique }}")
    }

    /**
     * Craft bars of 2 s with a shaped sub curve: [dip] quiet bars before each payoff, loud
     * after. dip < 0 leaves the curve steady at that payoff (no breakdown, no rise).
     */
    private fun ddCraft(bars: Int, vararg specs: Triple<Int, PayoffKind, Int>): CraftFeaturesV1 {
        val sub = MutableList(bars) { -20f }
        for ((bar, _, dip) in specs) {
            if (dip < 0) continue
            for (i in (bar - dip) until bar) if (i in sub.indices) sub[i] = -35f
            for (i in bar until minOf(bar + 4, bars)) sub[i] = -10f
        }
        return craft(bars = bars, payoffs = specs.map { (bar, kind, _) ->
            PayoffBar(bar = bar, timeMs = bar * 2_000L, kind = kind, score = .8f, subRiseDb = 0f, buildTension = .8f)
        }).copy(subDb = sub)
    }

    @Test fun trueDoubleDropNeedsVerifiedDropsOnBothSides() {
        // Reach rule: recomputed sub rise >= 5.6 dB (a one-bar dip counts), DROP or
        // CHORUS_PAYOFF, no score/tension floor. Bars are 2 s; B depth limit is 90 s.
        val ownerLike = track("b", bpm = 122.0, durationMs = 200_000L, craft = ddCraft(100,
            Triple(21, PayoffKind.DROP, 4),          // 42 s: verified (owner-reference shape, score irrelevant)
            Triple(31, PayoffKind.CHORUS_PAYOFF, 1), // 62 s: verified (one-bar breakdown counts)
            Triple(41, PayoffKind.DROP, 4),          // 82 s: verified
            Triple(51, PayoffKind.DROP, 4),          // 102 s: excluded by B depth (>45%)
            Triple(16, PayoffKind.DROP, -1),         // 32 s: excluded, no bass breakdown
        ))
        assertEquals(listOf(42_000L, 62_000L, 82_000L),
            ForbiddenFxGuard.verifiedDoubleDrops(ownerLike, outgoingSide = false).map { it.timeMs })
        assertTrue(ForbiddenFxGuard.hasVerifiedDoubleDrop(ownerLike, 42_050L, outgoingSide = false))
        assertFalse(ForbiddenFxGuard.hasVerifiedDoubleDrop(ownerLike, 32_000L, outgoingSide = false))
        assertFalse(ForbiddenFxGuard.hasVerifiedDoubleDrop(ownerLike, 102_000L, outgoingSide = false))
        // Deep incoming drops and short outgoing runways do not verify.
        val deep = track("b", bpm = 120.0, durationMs = 100_000L, craft = ddCraft(50, Triple(35, PayoffKind.DROP, 4)))
        assertTrue(ForbiddenFxGuard.verifiedDoubleDrops(deep, outgoingSide = false).isEmpty())
        assertTrue(ForbiddenFxGuard.verifiedDoubleDrops(deep, outgoingSide = true).isNotEmpty())

        val outTrack = track("a", bpm = 129.0, durationMs = 200_000L, craft = ddCraft(100, Triple(70, PayoffKind.DROP, 4)))
        assertTrue(ForbiddenFxGuard.doubleDropPairVerified(outTrack, ownerLike))
        // Tempo gap beyond about 6% ends the pair.
        assertFalse(ForbiddenFxGuard.doubleDropPairVerified(outTrack, ownerLike.copy(bpm = 140.0)))
        // Keys are judged by name (stored confidences are ~0 everywhere): a clash refuses
        // even at zero confidence; the diagonal neighbour at zero confidence still fits
        // (s07>s02 shape: A minor -> G major).
        assertFalse(ForbiddenFxGuard.doubleDropPairVerified(outTrack,
            ownerLike.copy(keyCamelot = "2A", keyConfidence = .1f)))
        assertTrue(ForbiddenFxGuard.doubleDropPairVerified(
            outTrack.copy(keyCamelot = "A minor", keyConfidence = 0f),
            ownerLike.copy(keyCamelot = "G major", keyConfidence = 0f)))
        assertFalse(ForbiddenFxGuard.doubleDropPairVerified(ownerLike.copy(craft = craft(bars = 100)), ownerLike))
    }

    @Test fun doubleDropGuardRefusesUnstampedAndUnverifiedPlans() {
        val outTrack = track("a", bpm = 120.0, durationMs = 200_000L, craft = ddCraft(100, Triple(70, PayoffKind.DROP, 4)))
        val inTrack = track("b", bpm = 120.0, durationMs = 200_000L, craft = ddCraft(100, Triple(20, PayoffKind.DROP, 4)))
        val request = PlannerRequest(1, outTrack, inTrack, djLevel = DjLevel.FESTIVAL,
            positionMs = 0, preferNoStemVariant = true)
        val base = plan(DjTechnique.DOUBLE_DROP, level = DjLevel.FESTIVAL, recipeParams = mapOf(
            com.music.bitchord.djmix.core.planner.MusicalEventAlignment.OUT_SOURCE_MS to 140_000.0,
            com.music.bitchord.djmix.core.planner.MusicalEventAlignment.IN_SOURCE_MS to 40_000.0,
        ))
        assertNull(ForbiddenFxGuard.guardPlan(request, base), "unstamped double drop is refused")
        val stamped = base.copy(recipeParams = base.recipeParams + (ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM to 1.0))
        val admitted = assertNotNull(ForbiddenFxGuard.guardPlan(request, stamped))
        assertEquals(1.0, admitted.recipeParams[ForbiddenFxGuard.DROP_PAYOFF_VERIFIED_PARAM])
        val wrongLanding = stamped.copy(recipeParams = stamped.recipeParams +
            (com.music.bitchord.djmix.core.planner.MusicalEventAlignment.IN_SOURCE_MS to 60_000.0))
        assertNull(ForbiddenFxGuard.guardPlan(request, wrongLanding), "stamped but unverified landing is refused")
        val noOutDrop = request.copy(outTrack = outTrack.copy(craft = craft(bars = 100)))
        assertNull(ForbiddenFxGuard.guardPlan(noOutDrop, stamped), "both sides must verify")
    }

    @Test fun scheduledGateChopIsAllowedOnlyOnStampedTrueDoubleDrops() {
        fun script(peak: Float, first: Double, last: Double, division: Float = 2f, stutter: Boolean = false,
            laneDeck: DeckTarget = DeckTarget.OUT) = TransitionScriptV1(
            planId = "gate-test", generation = 1, sampleRateHz = 48_000,
            outRegion = com.music.bitchord.djmix.core.contracts.AudioRegionRef(DeckTarget.OUT, "a", 0, 200_000, 48_000),
            inRegion = com.music.bitchord.djmix.core.contracts.AudioRegionRef(DeckTarget.IN, "b", 0, 200_000, 48_000),
            envelopes = listOf(EnvelopeLane(laneDeck, EnvelopeKind.GATE_DEPTH,
                listOf(0.0, first, (first + last) / 2, last, 20.0), listOf(0f, peak * .5f, peak, peak * .5f, 0f))),
            fxParams = ScriptFxParams(gate = GateFxParams(enabled = true, deck = laneDeck, beatSec = .5,
                divisionStepsPerBeat = division, isStutter = stutter, depthPeak = peak, rampBars = 2.0)),
        )
        val stamped = plan(DjTechnique.DOUBLE_DROP, level = DjLevel.FESTIVAL, recipeParams = mapOf(
            ForbiddenFxGuard.TRUE_DOUBLE_DROP_PARAM to 1.0,
        ), overlapMs = 40_000, swapMs = 16_000)
        // Strike at 16 s, bar 2 s: the scheduled window is [10 s, 14 s].
        assertNull(ForbiddenFxGuard.scheduledGateRefusal(stamped, script(.95f, 10.0, 14.0)))
        assertEquals("forbidden_unearned_gate_chop",
            ForbiddenFxGuard.scheduledGateRefusal(stamped.copy(recipeParams = emptyMap()), script(.95f, 10.0, 14.0)))
        assertEquals("forbidden_unearned_gate_chop",
            ForbiddenFxGuard.scheduledGateRefusal(stamped, script(.95f, 8.0, 14.0)))
        assertEquals("forbidden_unearned_gate_chop",
            ForbiddenFxGuard.scheduledGateRefusal(stamped, script(.95f, 10.0, 15.5)))
        assertEquals("forbidden_unearned_gate_chop",
            ForbiddenFxGuard.scheduledGateRefusal(stamped, script(.95f, 10.0, 14.0, stutter = true)))
        assertEquals("forbidden_unearned_gate_chop",
            ForbiddenFxGuard.scheduledGateRefusal(stamped, script(.95f, 10.0, 14.0, division = 4f)))
        // Today's swell gate (peak at most .55) is untouched, stamped or not.
        assertNull(ForbiddenFxGuard.scheduledGateRefusal(stamped.copy(recipeParams = emptyMap()), script(.5f, 8.0, 15.9)))
        assertNull(ForbiddenFxGuard.scheduledGateRefusal(stamped, script(.5f, 8.0, 15.9)))
    }

    @Test fun scoredDropMovesScaleTotalByTheRealPayoffAtLanding() {
        fun earnedPool(payoff: Float): List<Pair<TransitionPlanV1, MaestroJointRanker.CandidateScore>> {
            val incoming = track(
                "b", bpm = 120.0,
                craft = craft(bars = 64, payoffs = listOf(
                    PayoffBar(bar = 16, timeMs = 32_000, kind = PayoffKind.DROP, score = payoff, subRiseDb = 8f, buildTension = .8f),
                )),
                drops = listOf(DropEventV3(16_000, strength = .9f), DropEventV3(32_000, strength = .9f)),
            )
            val request = PlannerRequest(1, track("a", bpm = 120.0), incoming,
                djLevel = DjLevel.CLUB, positionMs = 20_000, preferNoStemVariant = true)
            val candidates = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            return MaestroJointRanker.scored(request, candidates)
        }

        val strong = earnedPool(.86f).filter { it.first.choreography?.technique in ForbiddenFxGuard.PAYOFF_GATED_TECHNIQUES }
        assertTrue(strong.isNotEmpty(), "earned drop moves reach scoring")
        for ((_, score) in strong) {
            val payoff = score.parts.getValue("payoffScore")
            assertEquals(.86, payoff, 1e-6)
            assertEquals((score.fit + score.parts.getValue("tilt")) * payoff, score.total, 1e-9)
        }

        // Same pair, threshold-grade payoff: every gated total scales down by .70/.86.
        val weak = earnedPool(.70f)
        for ((plan, score) in strong) {
            val match = weak.firstOrNull { (other, _) -> other.choreography?.technique == plan.choreography?.technique &&
                other.frozenExitMs == plan.frozenExitMs && other.frozenEntryMs == plan.frozenEntryMs &&
                other.overlapDurationMs == plan.overlapDurationMs }
            assertNotNull(match, "same gated placement scored at threshold payoff: $plan")
            assertEquals(.70, match.second.parts.getValue("payoffScore"), 1e-6)
            assertTrue(kotlin.math.abs(match.second.total / score.total - .70 / .86) < .01,
                "total scales with the real payoff: ${score.total} -> ${match.second.total}")
        }
    }

    @Test fun unearnedRiserPlansAreRefusedAndUnearnedRiserFlangerLanesAreSuppressed() {
        val dropTrack = track("b", bpm = 120.0, craft = craft(payoffs = listOf(
            PayoffBar(bar = 4, timeMs = 8_000, kind = PayoffKind.DROP, score = .80f, subRiseDb = 8f, buildTension = .8f),
        )))
        val noDropTrack = track("b", bpm = 120.0, craft = craft())
        val out = track("a", bpm = 120.0)
        fun request(inTrack: TrackAnalysisV3) =
            PlannerRequest(1, out, inTrack, djLevel = DjLevel.FESTIVAL, positionMs = 0, preferNoStemVariant = true)

        val riserPlan = plan(DjTechnique.RISER_BUILD_DROP, recipeId = "F1")
        assertNull(ForbiddenFxGuard.guardPlan(request(noDropTrack), riserPlan))
        val earned = assertNotNull(ForbiddenFxGuard.guardPlan(request(dropTrack), riserPlan))
        assertEquals(1.0, earned.recipeParams[ForbiddenFxGuard.DROP_PAYOFF_VERIFIED_PARAM])
        assertNull(ForbiddenFxGuard.guardPlan(request(noDropTrack), plan(DjTechnique.HARMONIC_RISER, recipeId = "F1")))

        val loopPlan = plan(DjTechnique.LOOP_EXTEND_RIDE, recipeId = "C5", overlapMs = 16_000, swapMs = 8_000)
        val noDropLoop = assertNotNull(ForbiddenFxGuard.guardPlan(request(noDropTrack), loopPlan))
        assertEquals(0.0, noDropLoop.recipeParams[ForbiddenFxGuard.DROP_PAYOFF_VERIFIED_PARAM])
        assertTrue(ClubEngineCurves(noDropLoop, noDropLoop.choreography!!).creativeFxLanes()
            .none { it.kind == EnvelopeKind.FLANGER_WET })
        val dropLoop = assertNotNull(ForbiddenFxGuard.guardPlan(request(dropTrack), loopPlan))
        assertEquals(1.0, dropLoop.recipeParams[ForbiddenFxGuard.DROP_PAYOFF_VERIFIED_PARAM])
        assertTrue(ClubEngineCurves(dropLoop, dropLoop.choreography!!).creativeFxLanes()
            .any { it.kind == EnvelopeKind.FLANGER_WET })

        val dropSwap = plan(DjTechnique.DROP_SWAP, recipeId = "F1", overlapMs = 16_000, swapMs = 8_000)
        // A drop swap never fires absent a real B drop at its landing.
        assertNull(ForbiddenFxGuard.guardPlan(request(noDropTrack), dropSwap))
        val dropSwapEarned = assertNotNull(ForbiddenFxGuard.guardPlan(request(dropTrack), dropSwap))
        assertTrue(ClubEngineCurves(dropSwapEarned, dropSwapEarned.choreography!!).rackLanes(DeckTarget.OUT)
            .any { it.kind == Vc109LaneKind.HARMONIC_RISER_LEVEL })
    }

    @Test fun hookBuildDropLandingNeedsRealDropScoreAndBuild() {
        // The detector's DROP label is the verified-drop verdict (composite threshold, or the
        // section-hinted floor for a drop that cuts in); the landing gate keeps the spec's
        // sub-bass return floor and a positive build, not a second composite-score gate.
        val anchor = CraftAnchors.Anchor(4, 8_000, 1.0)
        fun landing(payoff: PayoffBar) = CraftPlanner.landing(
            track("b", craft = craft(payoffs = listOf(payoff))), anchor, CraftMove.HOOK_BUILD_DROP,
        )
        val good = PayoffBar(4, 8_000, PayoffKind.DROP, .80f, 8f, .8f)
        assertTrue(landing(good))
        assertTrue(landing(good.copy(score = .47f)))
        assertFalse(landing(good.copy(kind = PayoffKind.CHORUS_PAYOFF)))
        assertFalse(landing(good.copy(buildTension = 0f)))
        assertFalse(landing(good.copy(subRiseDb = 5.5f)))
    }

    // ---- Rule 6: loops -------------------------------------------------------------------------

    @Test fun loopsNeedWholePhraseBarsAndVocalClosure() {
        val valid = HookLoop(4, 2, 8_000, 12_000, score = .80f, vocalClosure = .65f, hookSalience = .8f, vocal = .5f)
        val features = craft(phraseOffset = 0, loops = listOf(valid))
        assertNull(ForbiddenFxGuard.loopRefusal(valid, features, track("a", craft = features), CraftMove.PHRASE_LOOP_CARRY))
        assertEquals(listOf(valid), CraftPlanner.hooks(track("a", craft = features), CraftMove.PHRASE_LOOP_CARRY))

        val open = valid.copy(vocalClosure = .64f)
        assertEquals("forbidden_loop_mid_word", ForbiddenFxGuard.loopRefusal(open, features, track("a", craft = features)))
        assertTrue(CraftPlanner.hooks(track("a", craft = features.copy(loops = listOf(open))), CraftMove.PHRASE_LOOP_CARRY).isEmpty())

        val threeBars = valid.copy(bars = 3)
        assertEquals("forbidden_loop_not_whole_bars", ForbiddenFxGuard.loopRefusal(threeBars, features))
        val midPhrase = valid.copy(startBar = 5, startMs = 10_000, endMs = 14_000)
        assertEquals("forbidden_loop_mid_phrase", ForbiddenFxGuard.loopRefusal(midPhrase, features, track("a", craft = features)))
        assertTrue(CraftPlanner.hooks(track("a", craft = features.copy(loops = listOf(midPhrase))), CraftMove.PHRASE_LOOP_CARRY).isEmpty())
        val misaligned = valid.copy(endMs = 12_001)
        assertEquals("forbidden_loop_not_whole_bars", ForbiddenFxGuard.loopRefusal(misaligned, features))
        assertTrue(CraftPlanner.hooks(track("a", craft = features.copy(loops = listOf(misaligned))), CraftMove.PHRASE_LOOP_CARRY).isEmpty())

        assertEquals("forbidden_loop_low_score",
            ForbiddenFxGuard.loopRefusal(valid.copy(score = .71f), features, move = CraftMove.PHRASE_LOOP_CARRY))
        assertNull(ForbiddenFxGuard.loopRefusal(valid.copy(score = .72f), features, move = CraftMove.PHRASE_LOOP_CARRY))
        assertEquals("forbidden_loop_low_score",
            ForbiddenFxGuard.loopRefusal(valid.copy(score = .74f), features, move = CraftMove.HOOK_BUILD_DROP))
        assertNull(ForbiddenFxGuard.loopRefusal(valid.copy(score = .75f), features, move = CraftMove.HOOK_BUILD_DROP))
        assertEquals("forbidden_loop_low_hook_salience",
            ForbiddenFxGuard.loopRefusal(valid.copy(score = .80f, hookSalience = .4f), features, move = CraftMove.HOOK_BUILD_DROP))
    }

    @Test fun craftLoopPlansMustCarryAGuardedHook() {
        val good = HookLoop(4, 2, 8_000, 12_000, score = .80f, vocalClosure = .70f, hookSalience = .8f, vocal = .5f)
        val bad = good.copy(vocalClosure = .60f)
        val out = track("a", bpm = 120.0, craft = craft(loops = listOf(good)))
        val incoming = track("b", bpm = 120.0)
        val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.CLUB, positionMs = 0, preferNoStemVariant = true)
        val loopPlan = plan(DjTechnique.PHRASE_BLEND, recipeId = "S2", craft = CraftBlend(CraftMove.PHRASE_LOOP_CARRY, 8, 4),
            overlapMs = 24_000, swapMs = 16_000, exitMs = 0, loopStartSec = 8.0, loopEndSec = 12.0)
        assertNotNull(ForbiddenFxGuard.guardPlan(request, loopPlan))
        val badOut = out.copy(craft = craft(loops = listOf(bad)))
        assertNull(ForbiddenFxGuard.guardPlan(request.copy(outTrack = badOut), loopPlan))
    }

    @Test fun validWholeBarPhraseStartOutroLoopIsAvailableForLongBlend() {
        // The clean outro exposes a valid whole-bar phrase-start A-loop slice (16 beats = 4 bars),
        // so the good A-loop extension is available to keep a 16-bar phrase blend uncapped.
        val shortRunway = track("short", bpm = 120.0, durationMs = 90_000).copy(beatsPerBar = 4)
        val slice = assertNotNull(AutoOutroExtender.capture(shortRunway, 80_000, 89_000),
            "clean outro must expose a valid whole-bar phrase-start loop")
        assertEquals(16, slice.beats)
        assertEquals(0, slice.beats % shortRunway.beatsPerBar)
        assertTrue(shortRunway.structure.phrases.any { kotlin.math.abs(it.timeMs - slice.startMs) <= 200L },
            "loop starts on a phrase start: ${slice.startMs}")
        val request = PlannerRequest(1, shortRunway, track("in", bpm = 124.0).copy(beatsPerBar = 4),
            djLevel = DjLevel.FESTIVAL, positionMs = 0, minExitMs = 70_000, preferNoStemVariant = true)
        val blends = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .filter { it.choreography?.technique == DjTechnique.PHRASE_BLEND && it.choreography?.craft == null }
        assertTrue(blends.isNotEmpty(), "short-runway blend still planned")
    }

    @Test fun shortRunwayWithoutValidOutroLoopClampsSixteenBarBlendToEightBars() {
        // Same short runway, but the outro window is sung, so no valid whole-bar phrase-start loop
        // exists. A 16-bar blend would have to fake a loop; the placement must clamp to 8 bars.
        val sungOutro = track("short-sung", bpm = 120.0, durationMs = 90_000,
            vocal = { ms -> if (ms in 60_000L..90_000L) .70f else 0f }).copy(beatsPerBar = 4)
        val request = PlannerRequest(1, sungOutro, track("in", bpm = 124.0).copy(beatsPerBar = 4),
            djLevel = DjLevel.FESTIVAL, positionMs = 0, minExitMs = 70_000, preferNoStemVariant = true)
        val blends = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries).candidates
            .filter { it.choreography?.technique == DjTechnique.PHRASE_BLEND && it.choreography?.craft == null }
        assertTrue(blends.isNotEmpty(), "short-runway blend still planned")
        val natural = blends.filter { it.choreography?.outgoingLoopStartSec == null }
        assertTrue(natural.isNotEmpty(),
            "a natural clamped blend is planned without a loop: ${blends.map { it.overlapDurationMs to it.choreography?.outgoingLoopStartSec }}")
        assertTrue(natural.all { it.overlapDurationMs <= 16_000L },
            "16-bar blend clamps to 8 bars: ${natural.map { it.overlapDurationMs }}")
        assertTrue(natural.any { it.overlapDurationMs in 14_000L..16_000L },
            "8-bar blend fits naturally without a fabricated outro loop: ${natural.map { it.overlapDurationMs }}")
        assertTrue(blends.none { it.overlapDurationMs > 16_000L && it.choreography?.outgoingLoopStartSec != null },
            "no fake 16-bar loop is fabricated: ${blends.map { it.overlapDurationMs to it.choreography?.outgoingLoopStartSec }}")
    }
}
