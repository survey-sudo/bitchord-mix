package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.AudioRegionRef
import com.music.bitchord.djmix.core.contracts.BrakeFxParams
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
import com.music.bitchord.djmix.core.contracts.EnvelopeKind
import com.music.bitchord.djmix.core.contracts.EnvelopeLane
import com.music.bitchord.djmix.core.contracts.MixOutcome
import com.music.bitchord.djmix.core.contracts.MixVerdict
import com.music.bitchord.djmix.core.contracts.PhraseBoundaryV3
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.ScriptFxParams
import com.music.bitchord.djmix.core.contracts.SectionType
import com.music.bitchord.djmix.core.contracts.SongStructureV3
import com.music.bitchord.djmix.core.contracts.SpinbackFxParams
import com.music.bitchord.djmix.core.contracts.StemKind
import com.music.bitchord.djmix.core.contracts.StructureSectionV3
import com.music.bitchord.djmix.core.contracts.TapeStopFxParams
import com.music.bitchord.djmix.core.contracts.TimeRangeMs
import com.music.bitchord.djmix.core.contracts.TrackAnalysisV3
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.contracts.TransitionScriptV1
import com.music.bitchord.djmix.core.recipes.ForbiddenFxGuard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransitionPlannerCoreTest {

    private fun makeTrack(
        id: String,
        bpm: Double = 120.0,
        durationMs: Long = 120_000L,
        gridConf: Float = 0.85f,
        key: String = "8A",
        silentIntroEndMs: Long = 0L,
        audibleEndMs: Long = durationMs,
        vocalFrames: List<Float> = List((durationMs / 20L).toInt()) { 0.05f },
        sections: List<StructureSectionV3> = emptyList(),
    ): TrackAnalysisV3 {
        val beatMs = (60_000.0 / bpm).toLong()
        val barMs = beatMs * 4L
        val beats = (0L until durationMs step beatMs).toList()
        val downs = (0L until durationMs step barMs).toList()
        val phrases = (0L until durationMs step barMs * 8L).mapIndexed { i, t -> PhraseBoundaryV3(t, i * 8) }
        val resolvedSections = sections.ifEmpty {
            listOf(
                StructureSectionV3(0L, durationMs / 3L, type = SectionType.INTRO),
                StructureSectionV3(durationMs / 3L, (durationMs * 2L) / 3L, type = SectionType.CHORUS),
                StructureSectionV3((durationMs * 2L) / 3L, durationMs, type = SectionType.OUTRO),
            )
        }
        return TrackAnalysisV3(
            trackId = id, durationMs = durationMs, analysisLevel = AnalysisLevel.FULL,
            bpm = bpm, gridConfidence = gridConf, beatsMs = beats, downbeatsMs = downs,
            keyCamelot = key, keyConfidence = 0.85f, vocalPresence50fps = vocalFrames,
            structure = SongStructureV3(sections = resolvedSections, phrases = phrases),
            silentIntroEndMs = silentIntroEndMs, audibleEndMs = audibleEndMs,
        )
    }

    private fun requireOk(verdict: MixVerdict): TransitionPlanV1 = requirePlanVerdict(verdict)

    private fun requireOk(outcome: MixOutcome<TransitionPlanV1>): TransitionPlanV1 =
        (outcome as? MixOutcome.Ok<TransitionPlanV1>)?.value ?: error("Expected Ok, got $outcome")

    private fun requireRefused(verdict: MixVerdict): RefusalReason = requireAbstainVerdict(verdict).reason

    private fun requireRefused(outcome: MixOutcome<TransitionPlanV1>): RefusalReason =
        (outcome as? MixOutcome.Refused)?.reason ?: error("Expected Refused, got $outcome")

    @Test
    fun clubAcapellaUsesVocalStemsAndDryOpeningDoesNotSkipFirstWord() {
        val loudVocal = List(6_000) { 0.8f }
        // A§4.4 hard-rejects mid-vocal exit for every recipe EXCEPT the deliberate acapella
        // techniques (C3 Acapella ride at CLUB, F4 Acapella mashup at FESTIVAL), which isolate
        // and ride the outgoing vocal by design. Here C3 is the only eligible winner.
        val exitOk = requireOk(
            PairPlanner.plan(
                PlannerRequest(1L, makeTrack("out-v", vocalFrames = loudVocal), makeTrack("in-c"), djLevel = DjLevel.CLUB, positionMs = 0L),
            ),
        )
        assertEquals("C3", exitOk.recipeId)
        assertTrue(exitOk.requiredStems.any { it.deck == DeckTarget.OUT && it.stem == StemKind.VOCALS })

        val outClean = makeTrack("out-c")
        val inVocal = makeTrack("in-v", vocalFrames = loudVocal)
        for (level in listOf(DjLevel.SUBTLE, DjLevel.CLUB)) {
            val result = requireOk(PairPlanner.plan(PlannerRequest(2L, outClean, inVocal,
                djLevel = level, positionMs = 0L, preferNoStemVariant = true)))
            assertEquals(0L, result.frozenEntryMs)
            assertTrue(result.requiredStems.isEmpty())
            assertNull(result.choreography?.incomingLoopReleaseMixSec, "Never repeat the incoming lead vocal")
        }
    }

    @Test fun documentedFirstWordIsAValidDryEntryRatherThanAMidPhraseCut() {
        val incoming = makeTrack("in-first-word", vocalFrames = List(6_000) { .8f }).copy(
            lyricSpans = listOf(com.music.bitchord.djmix.core.contracts.LyricPhraseSpan(0, 2_000)))
        val plan = requireOk(PairPlanner.plan(PlannerRequest(3, makeTrack("out-clean"), incoming,
            djLevel = DjLevel.CLUB, positionMs = 0, preferNoStemVariant = true)))
        assertEquals(0L, plan.frozenEntryMs)
    }

    @Test
    fun blendableFestivalPairPicksMusicalRecipeNeverAbrupt() {
        val plan = requireOk(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 10L, outTrack = makeTrack("out-blend", bpm = 124.0, key = "8A"),
                    inTrack = makeTrack("in-blend", bpm = 126.0, key = "9A"),
                    djLevel = DjLevel.FESTIVAL, positionMs = 10_000L, transitionsSinceLastAbrupt = 20,
                ),
            ),
        )
        assertTrue(plan.recipeId !in setOf("F2", "F7", "F9"), "Expected musical blend, got ${plan.recipeId}")
        val move = plan.choreography
        assertTrue(move?.beatMatched == true, "Expected a beat-matched move, got ${plan.recipeId}/${move?.technique}")
        assertEquals(move?.technique?.trueDjRecipeId, plan.recipeId)
        assertEquals(100, plan.mixEnergy)
        assertTrue(plan.placementReasons.isNotEmpty())
        assertEquals(1.0, CamelotKey.parse("8A")!!.compatibilityScore(CamelotKey.parse("8A")!!))
        assertEquals(0.88, CamelotKey.parse("8A")!!.compatibilityScore(CamelotKey.parse("9A")!!))
        assertEquals(0.65, CamelotKey.parse("8A")!!.compatibilityScore(CamelotKey.parse("10A")!!))
        assertEquals(0.25, CamelotKey.parse("8A")!!.compatibilityScore(CamelotKey.parse("3B")!!))
    }

    @Test
    fun brakeAndSpinbackRecipesAreRefusedEvenWhenForcedAtFestival() {
        val out = makeTrack("out-j", bpm = 100.0)
        val abruptOnly = listOf(BuiltInRecipeCatalog.F2, BuiltInRecipeCatalog.F7)
        // 1.10-mix+1: the brake/vinyl-stop/spinback/slam family is banned, so every route that
        // used to accept F2/F7 at Festival with a tempo jump + cooldown now refuses it.
        for (request in listOf(
            PlannerRequest(1L, out, makeTrack("in-15", bpm = 115.0), djLevel = DjLevel.CLUB, positionMs = 0L, transitionsSinceLastAbrupt = 10),
            PlannerRequest(2L, out, makeTrack("in-9", bpm = 109.0), djLevel = DjLevel.FESTIVAL, positionMs = 0L, outGenus = "POP", inGenus = "POP", transitionsSinceLastAbrupt = 10),
            PlannerRequest(3L, out, makeTrack("in-15b", bpm = 115.0), djLevel = DjLevel.FESTIVAL, positionMs = 0L, transitionsSinceLastAbrupt = 7),
            PlannerRequest(5L, out, makeTrack("in-9g", bpm = 109.0), djLevel = DjLevel.FESTIVAL, positionMs = 0L, outGenus = "HIPHOP", inGenus = "DANCE", transitionsSinceLastAbrupt = 8),
        )) {
            val result = PairPlanner.plan(request, abruptOnly)
            assertEquals(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, requireRefused(result), "expected forbidden-family refusal, got $result")
        }
        assertTrue(BuiltInRecipeCatalog.F2.enabled.not())
        assertTrue(BuiltInRecipeCatalog.F7.enabled.not())
        assertTrue(BuiltInRecipeCatalog.F9.enabled.not())
    }

    @Test
    fun reEnabledForbiddenRecipeIsStillRefusedAtSelection() {
        // A catalog override that re-enables F2 must not resurrect the banned family.
        val resurrected = BuiltInRecipeCatalog.F2.copy(enabled = true)
        val out = makeTrack("out-j2", bpm = 100.0)
        val result = PairPlanner.plan(
            PlannerRequest(9L, out, makeTrack("in-j2", bpm = 115.0), djLevel = DjLevel.FESTIVAL, positionMs = 0L, transitionsSinceLastAbrupt = 20),
            listOf(resurrected),
        )
        assertEquals(RefusalReason.CHOREOGRAPHY_UNAVAILABLE, requireRefused(result))
    }

    @Test
    fun forbiddenFxGuardRefusesRecipesScriptsAndCapabilities() {
        assertTrue(ForbiddenFxGuard.recipeRefusal("F2") != null)
        assertTrue(ForbiddenFxGuard.recipeRefusal("F7") != null)
        assertTrue(ForbiddenFxGuard.recipeRefusal("F9") != null)
        assertTrue(ForbiddenFxGuard.recipeRefusal("F5") == null)
        assertTrue(ForbiddenFxGuard.recipeRefusal("S1") == null)

        // Enabled brake/tape-stop/spinback processors are refused in a materialized script.
        val brake = ScriptFxParams(brake = BrakeFxParams(enabled = true))
        val tape = ScriptFxParams(tapeStop = TapeStopFxParams(enabled = true))
        val spin = ScriptFxParams(spinback = SpinbackFxParams(enabled = true))
        assertTrue(ForbiddenFxGuard.refusal(brake) != null)
        assertTrue(ForbiddenFxGuard.refusal(tape) != null)
        assertTrue(ForbiddenFxGuard.refusal(spin) != null)
        assertTrue(ForbiddenFxGuard.refusal(ScriptFxParams()) == null)

        // Disabled processors stay legal so legacy descriptive metadata still parses.
        assertTrue(ForbiddenFxGuard.refusal(ScriptFxParams(brake = BrakeFxParams(enabled = false))) == null)

        // A BRAKE automation lane without its processor is refused as an orphaned banned lane.
        val lane = TransitionScriptV1(
            planId = "p", generation = 1L,
            outRegion = AudioRegionRef(DeckTarget.OUT, "o", 0L, 1_000L),
            inRegion = AudioRegionRef(DeckTarget.IN, "i", 0L, 1_000L),
            envelopes = listOf(EnvelopeLane(DeckTarget.OUT, EnvelopeKind.BRAKE, listOf(0.0, 0.5), listOf(0f, 1f))),
        )
        assertTrue(ForbiddenFxGuard.refusal(lane) != null)
    }

    @Test
    fun lowConfidenceCannotSelectAnUnqualifiedRollOrAPlainFade() {
        val plan = requireOk(
            PairPlanner.plan(
                PlannerRequest(
                    6L,
                    makeTrack("out-low", bpm = 100.0, gridConf = 0.25f),
                    makeTrack("in-low", bpm = 120.0, gridConf = 0.30f),
                    djLevel = DjLevel.FESTIVAL, positionMs = 0L, transitionsSinceLastAbrupt = 20,
                ),
            ),
        )
        assertTrue(plan.recipeId !in setOf("F11", "S4", "S5", "F5"))
        assertTrue(plan.choreography?.beatMatched == false)
    }

    @Test
    fun handoffQualifierRejectsOutOfBoundsPcmBeforeFreezing() {
        val res = PairPlanner.plan(
            PlannerRequest(
                generation = 7L, outTrack = makeTrack("out-h"), inTrack = makeTrack("in-h"),
                djLevel = DjLevel.SUBTLE, positionMs = 0L, outDecodeRangeMs = TimeRangeMs(0L, 4_000L),
            ),
        )
        assertEquals(RefusalReason.HANDOFF_PCM_BEFORE_PROTECTED_EVENT, requireRefused(res))
    }

    /**
     * vc95 incident shape: 101.01 -> 139.53 BPM (a ~38% gap, far beyond any clean stretch),
     * outgoing track 208521 ms, incoming handover at 780 ms. The planner must not leave the
     * outgoing track at ~35% of its length for a gap the renderer cannot stretch across.
     */
    @Test
    fun unstretchableTempoGapNeverExitsBeforeFinishedOutgoingMaterial() {
        val out = makeTrack("out-vc95", bpm = 101.01, durationMs = 208_521L)
        val inn = makeTrack("in-vc95", bpm = 139.53, durationMs = 200_000L)
        val plan = requireOk(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 19L, outTrack = out, inTrack = inn,
                    djLevel = DjLevel.FESTIVAL, positionMs = 0L, transitionsSinceLastAbrupt = 20,
                ),
            ),
        )
        val lastChorusEnd = out.structure.sections
            .filter {
                it.type == SectionType.CHORUS || it.type == SectionType.POST_CHORUS ||
                    it.type == SectionType.HOOK || it.type == SectionType.DROP
            }
            .maxOfOrNull { it.endMs } ?: 0L
        assertTrue(
            plan.frozenExitMs >= lastChorusEnd,
            "unstretchable gap exit ${plan.frozenExitMs}ms must not abandon music before $lastChorusEnd ms",
        )
        assertTrue(plan.recipeId != "F2" && plan.recipeId != "F7" && plan.recipeId != "F9")
    }

    @Test
    fun missingStructureStillRefusesEarlyExitForUnstretchableGap() {
        // No sections and no phrases: structure cannot justify an early exit, so the
        // finished-material rule must fall back to "leave a full phrase of outgoing music".
        val out = makeTrack("out-nostruct", bpm = 101.01, durationMs = 208_521L).copy(
            structure = SongStructureV3(phrases = emptyList(), sections = emptyList()),
        )
        val inn = makeTrack("in-nostruct", bpm = 139.53, durationMs = 200_000L)
        val plan = requireOk(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 20L, outTrack = out, inTrack = inn,
                    djLevel = DjLevel.FESTIVAL, positionMs = 0L, transitionsSinceLastAbrupt = 20,
                ),
            ),
        )
        // One 8-bar phrase at 101.01 BPM is ~19.0 s; exiting at ~35% of 208.5 s would be ~73 s.
        assertTrue(
            plan.frozenExitMs > out.durationMs / 2L,
            "expected a late exit with no structure, got ${plan.frozenExitMs}ms of ${out.durationMs}ms",
        )
    }

    @Test
    fun noStructureCleanTempoPairStillRefusesEarlyExit() {
        // The acceptance defect: with no analysed sections/phrases AND a clean tempo gap, an
        // early exit used to pass because nothing penalised it. Positive structural evidence is
        // required for any exit before finished material, regardless of how well the tempos fit.
        val out = makeTrack("out-nostruct-clean", bpm = 120.0, durationMs = 208_521L).copy(
            structure = SongStructureV3(phrases = emptyList(), sections = emptyList()),
        )
        val inn = makeTrack("in-nostruct-clean", bpm = 122.0, durationMs = 200_000L)
        val request = PlannerRequest(
            generation = 23L, outTrack = out, inTrack = inn,
            djLevel = DjLevel.CLUB, positionMs = 0L, transitionsSinceLastAbrupt = 20,
        )
        val barMs = (60_000.0 / 120.0).toLong() * 4L
        val phraseMs = 8L * barMs
        val safeEnd = out.audibleEndMs.coerceAtMost(out.durationMs) - 250L
        // The structureless threshold snaps down onto the phrase grid (see finishedMaterialFromMs),
        // so a real cue anchor exists at or after it.
        val finishedFrom = ((safeEnd - phraseMs) / barMs) * barMs

        // Exact, deterministic check at the evaluator: an early exit with no structure and a
        // clean (well inside maxStretch) tempo gap must be REJECTED, not merely scored low.
        val recipe = BuiltInRecipeCatalog.C1
        val early = TransitionCandidate(
            exitMs = 16_000L, entryMs = 0L, swapMs = 24_000L,
            overlapBars = 4, overlapDurationMs = 4 * barMs, barDurationMs = barMs,
            geometry = TransitionGeometry.STRAIGHT,
        )
        val verdict = PlacementEvaluator.evaluate(
            request = request, candidate = early, recipe = recipe,
            tempoDeltaPct = TrackSignalOps.tempoDeltaPct(out.bpm, inn.bpm), harmonyScore = 1.0,
        )
        assertTrue(
            verdict is PlacementVerdict.Rejected,
            "clean-tempo early exit with no measured structure must be rejected, got $verdict",
        )

        // And the planner never freezes such an exit either.
        when (val verdict = PairPlanner.plan(request)) {
            is MixVerdict.Planned -> assertTrue(
                verdict.plan.outgoingAt(verdict.plan.approachMs) >= finishedFrom,
                "clean-tempo early exit ${verdict.plan.frozenExitMs}ms must not precede finished material ${finishedFrom}ms",
            )
            is MixVerdict.Floor -> assertTrue(
                (verdict.plan?.outgoingAt(verdict.plan.approachMs) ?: finishedFrom) >= finishedFrom,
                "clean-tempo early floor exit must not precede finished material ${finishedFrom}ms",
            )
            is MixVerdict.AbstainGapless -> Unit // abstaining is acceptable; an early exit is not
            is MixVerdict.ThermalDeferred -> throw AssertionError("unexpected thermal deferral: ${verdict.detail}")
        }
    }

    @Test
    fun earnedEarlyExitKeepsStructureEvidenceAndStaysAvailable() {
        // A breakdown in the middle gives a legitimate early exit; it must remain selectable
        // rather than being suppressed by a flat penalty.
        val barMs = (240_000.0 / 120.0).toLong()
        val breakdownStart = 32 * barMs
        val breakdownEnd = 40 * barMs
        val out = makeTrack(
            "out-earned", bpm = 120.0, durationMs = 120_000L,
            sections = listOf(
                StructureSectionV3(0L, breakdownStart, type = SectionType.CHORUS),
                StructureSectionV3(breakdownStart, breakdownEnd, type = SectionType.BREAKDOWN),
                StructureSectionV3(breakdownEnd, 120_000L, type = SectionType.CHORUS),
                StructureSectionV3(100_000L, 120_000L, type = SectionType.OUTRO),
            ),
        )
        val plan = requireOk(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 21L, outTrack = out, inTrack = makeTrack("in-earned", bpm = 120.0),
                    djLevel = DjLevel.CLUB, positionMs = 0L, transitionsSinceLastAbrupt = 20,
                ),
            ),
        )
        assertTrue(plan.frozenExitMs >= 0L)
        assertTrue(plan.recipeId.isNotBlank())
    }

    @Test
    fun halfDoubleTimePairPlansWithoutInventedStretch() {
        // 87 -> 174 BPM folds to the same tempo; the planner must accept the octave pair and
        // stay inside the existing clean rate window.
        val out = makeTrack("out-half", bpm = 87.0, durationMs = 180_000L)
        val inn = makeTrack("in-double", bpm = 174.0, durationMs = 180_000L)
        val plan = requireOk(
            PairPlanner.plan(
                PlannerRequest(
                    generation = 22L, outTrack = out, inTrack = inn,
                    djLevel = DjLevel.CLUB, positionMs = 0L, transitionsSinceLastAbrupt = 20,
                ),
            ),
        )
        assertTrue(plan.frozenExitMs >= 0L)
        assertTrue(plan.recipeId.isNotBlank())
    }

    @Test
    fun lastResortMusicalExitPicksLastPhraseDownbeatNotPositionMs() {
        val out = makeTrack("out-lr", bpm = 120.0, durationMs = 120_000L, audibleEndMs = 119_000L)
        val inn = makeTrack("in-lr", bpm = 120.0, silentIntroEndMs = 2_000L)
        val pos = 99_500L
        val request = PlannerRequest(8L, out, inn, djLevel = DjLevel.SUBTLE, positionMs = pos)
        val plan = requireOk(PairPlanner.planLastResortMusicalExit(request))
        assertTrue(plan.isFloor)
        assertTrue(requireOk(PairPlanner.plan(request)).planId != plan.planId)
        assertTrue(plan.requiredStems.isEmpty())
        assertTrue(plan.frozenExitMs in out.downbeatsMs)
        assertTrue(plan.frozenExitMs > pos)
        assertTrue(plan.frozenEntryMs >= inn.silentIntroEndMs)
    }
}
