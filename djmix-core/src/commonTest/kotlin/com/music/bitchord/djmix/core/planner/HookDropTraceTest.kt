package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.CraftBlend
import com.music.bitchord.djmix.core.contracts.CraftFeaturesV1
import com.music.bitchord.djmix.core.contracts.CraftMove
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.DjTechnique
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
import com.music.bitchord.djmix.core.planner.maestro.MaestroJointRanker
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The HOOK_BUILD_DROP funnel rendered by [PlanTrace.detail]: each real gate that stops the move
 * leaves its own code, so a phone trace separates missing craft, an absent married floor, loop
 * and drop eligibility, masks, and the rank conditions instead of one placement counter soup.
 */
class HookDropTraceTest {
    // ---- generation funnel (the fixture MarriedBlendTest proves generates a hook plan) ----

    private val hook = HookLoop(76, 2, 182400, 187200, .9f, .95f, .8f, .5f)
    private val drop = PayoffBar(16, 38400, PayoffKind.DROP, .85f, 8f, .8f)

    private fun features(loops: List<HookLoop> = listOf(hook), payoffs: List<PayoffBar> = listOf(drop),
        hats16: List<Float> = emptyList()) =
        craft(90, 0).copy(percussive = .8f, loops = loops, payoffs = payoffs, hats16 = hats16)

    private fun hookOut(features: CraftFeaturesV1) = track("a", 100.0).copy(craft = features)
    private fun hookIn(features: CraftFeaturesV1) = track("b", 100.0).copy(craft = features)

    private fun generated(out: TrackAnalysisV3, incoming: TrackAnalysisV3,
        positionMs: Long = 20_000): Pair<List<TransitionPlanV1>, String> {
        val trace = PlanTrace()
        val request = PlannerRequest(1, out, incoming, djLevel = DjLevel.FESTIVAL, positionMs = positionMs)
        val plans = ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries, trace).candidates
        return plans to trace.detail(request)
    }

    private fun assertNoHook(plans: List<TransitionPlanV1>, detail: String) {
        assertTrue(plans.none { it.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP },
            "no hook plan expected: $detail")
    }

    @Test fun generatedHookReportsStageGeneratedAndBestValues() {
        val (plans, detail) = generated(hookOut(features()), hookIn(features()))
        assertTrue(plans.any { it.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP }, detail)
        assertTrue(detail.contains("hook=stage=generated"), detail)
        assertTrue(detail.contains("generated="), detail)
        assertTrue(detail.contains("loopBest=0.9/0.8"), detail)
        assertTrue(detail.contains("dropBest=0.85"), detail)
    }

    @Test fun lowConfidenceKeysStillGenerateHookOnVerifiedDrop() {
        // Native key confidence is a margin-scaled score that rarely reaches the old label
        // floor; spec KEY_MATCH also passes on low overlap roughness, so unreliable labels
        // must not veto an otherwise verified drop/loop pair at the offer stage.
        val out = hookOut(features()).copy(keyCamelot = "8A", keyConfidence = 0f)
        val incoming = hookIn(features()).copy(keyCamelot = "3A", keyConfidence = 0f)
        val (plans, detail) = generated(out, incoming)
        assertTrue(plans.any { it.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP }, detail)
        assertTrue(detail.contains("stage=generated"), detail)
        assertTrue(!detail.contains("hits=keys"), detail)
    }

    @Test fun distantReliableKeysWithRoughOverlapAreMasked() {
        // The generation mask remains the exact KEY_CLASH gate: reliable labels at wheel
        // distance 5 over a minor-second chroma clash refuse the hook by name.
        fun oneHot(pitch: Int, beats: Int) = List(beats) {
            List(12) { if (it == pitch) 1f else 0f }
        }
        val outTrack = hookOut(features())
        val inTrack = hookIn(features()).copy(keyCamelot = "3A", keyConfidence = .9f,
            perBeatChroma = oneHot(1, hookIn(features()).beatsMs.size))
        val out = outTrack.copy(perBeatChroma = oneHot(0, outTrack.beatsMs.size))
        val (plans, detail) = generated(out, inTrack)
        assertNoHook(plans, detail)
        assertTrue(detail.contains("mask-key"), detail)
    }

    @Test fun missingCraftOnEitherSideIsNamed() {
        val (inPlans, inDetail) = generated(hookOut(features()), track("b", 100.0))
        assertNoHook(inPlans, inDetail)
        assertTrue(inDetail.contains("stage=craft"), inDetail)
        assertTrue(inDetail.contains("no-craft-in"), inDetail)

        val (outPlans, outDetail) = generated(track("a", 100.0), hookIn(features()))
        assertNoHook(outPlans, outDetail)
        assertTrue(outDetail.contains("no-craft-out"), outDetail)
    }

    @Test fun loopScoreAndSalienceFloorsAreNamedSeparately() {
        val (scorePlans, scoreDetail) = generated(
            hookOut(features(loops = listOf(hook.copy(score = .74f)))), hookIn(features()))
        assertNoHook(scorePlans, scoreDetail)
        assertTrue(scoreDetail.contains("loop:forbidden_loop_low_score"), scoreDetail)
        assertTrue(scoreDetail.contains("hooks-empty"), scoreDetail)
        assertTrue(scoreDetail.contains("loopBest=0.74/0.8"), scoreDetail)

        val (salPlans, salDetail) = generated(
            hookOut(features(loops = listOf(hook.copy(hookSalience = .4f)))), hookIn(features()))
        assertNoHook(salPlans, salDetail)
        assertTrue(salDetail.contains("loop:forbidden_loop_low_hook_salience"), salDetail)
        assertTrue(salDetail.contains("loopBest=0.9/0.4"), salDetail)
    }

    @Test fun dropLandingSubRiseIsNamedWithItsBestScore() {
        val weak = drop.copy(subRiseDb = 0f)
        val (plans, detail) = generated(hookOut(features()), hookIn(features(payoffs = listOf(weak))))
        assertNoHook(plans, detail)
        assertTrue(detail.contains("landing-subrise"), detail)
        assertTrue(detail.contains("dropBest=0.85"), detail)
    }

    @Test fun hookBeforeTheExitFloorIsNamed() {
        // An early loop (bar 40) sits below the outgoing landing floor (62% of the safe end)
        // while the late married floors still generate, so the hook reaches the floor filter.
        val early = HookLoop(40, 2, 96_000, 100_800, .9f, .95f, .8f, .5f)
        val (plans, detail) = generated(hookOut(features(loops = listOf(early))), hookIn(features()))
        assertNoHook(plans, detail)
        assertTrue(detail.contains("hooks-below-floor"), detail)
    }

    @Test fun grooveMaskIsNamed() {
        val outHats = List(160) { if (it % 16 == 0) 1f else 0f }
        val inHats = List(160) { if (it % 16 == 15) 1f else 0f }
        val (plans, detail) = generated(
            hookOut(features(hats16 = outHats)), hookIn(features(hats16 = inHats)))
        assertNoHook(plans, detail)
        assertTrue(detail.contains("mask-groove"), detail)
    }

    // ---- rank funnel ----

    @Test fun keptHookReportsItsRankIndex() {
        val trace = PlanTrace()
        val ordered = MaestroJointRanker.craftOrder(request(),
            listOf(married("married-8-8", 8, 8, total = .571), hookEntry("hook", total = .5)), null, trace)
        assertEquals("hook", ordered.first().first.planId)
        assertEquals("kept@0", trace.hookDrop.rank)
        assertTrue(trace.detail(request()).contains("rank=kept@0"), trace.detail(request()))
    }

    @Test fun hookWithoutSafeFloorIsDroppedByName() {
        val trace = PlanTrace()
        val ordered = MaestroJointRanker.craftOrder(request(),
            listOf(entry("blend", total = .9), hookEntry("hook", total = .5)), null, trace)
        assertTrue(ordered.none { it.first.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP })
        assertEquals("dropped:no-safe-floor", trace.hookDrop.rank)
    }

    @Test fun hookBehindUnreplaceableBestIsDroppedByName() {
        val trace = PlanTrace()
        val muffle = entry("muffle-in", total = .99, technique = DjTechnique.MUFFLE_FILTER_OPEN)
        val ordered = MaestroJointRanker.craftOrder(request(),
            listOf(muffle, married("married-8-8", 8, 8, total = .571), hookEntry("hook", total = .5)), null, trace)
        assertTrue(ordered.none { it.first.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP })
        assertEquals("dropped:best-not-replaceable", trace.hookDrop.rank)
    }

    @Test fun hookFailingTheUpgradesFilterIsDroppedByName() {
        val trace = PlanTrace()
        val costly = hookEntry("hook", total = .5, parts = mapOf("dualVocalCost" to 1.0))
        val ordered = MaestroJointRanker.craftOrder(request(),
            listOf(married("married-8-8", 8, 8, total = .571), costly), null, trace)
        assertTrue(ordered.none { it.first.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP })
        assertEquals("dropped:vocal-cost", trace.hookDrop.rank)
    }

    @Test fun scoredRejectionNamesTheCraftMoveNotTheSharedTechnique() {
        val trace = PlanTrace()
        val (plan, _) = hookEntry("hook", total = .5)
        trace.reject(plan, "verifier:clipping")
        val detail = trace.detail(request())
        assertTrue(detail.contains("verifier:clipping=HOOK_BUILD_DROP"), detail)
        assertTrue(trace.hookDrop.summary().contains("scored:verifier=1"), trace.hookDrop.summary())
    }

    @Test fun tracedAndUntracedGenerationAgree() {
        fun ids(trace: PlanTrace?): List<String> {
            val request = PlannerRequest(1, hookOut(features()), hookIn(features()),
                djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
            return ClubEnginePlanner.generateCandidates(request, BuiltInRecipeCatalog.entries, trace)
                .candidates.map { it.planId }
        }
        assertEquals(ids(null), ids(PlanTrace()))
    }

    @Test fun tracedAndUntracedCraftOrderAgree() {
        val longBlend = entry("phrase-blend", total = .966, overlapMs = 70_000,
            parts = mapOf("defaultLongBlend" to 1.0))
        val scenarios = listOf(
            listOf(married("married-8-8", 8, 8, total = .571), hookEntry("hook", total = .5)),
            listOf(entry("blend", total = .9), hookEntry("hook", total = .5)),
            listOf(entry("muffle-in", total = .99, technique = DjTechnique.MUFFLE_FILTER_OPEN),
                married("married-8-8", 8, 8, total = .571), hookEntry("hook", total = .5)),
            listOf(married("married-8-8", 8, 8, total = .571),
                hookEntry("hook", total = .5, parts = mapOf("dualVocalCost" to 1.0))),
            listOf(longBlend, married("married-8-8", 8, 8, total = .571, overlapMs = 40_000),
                hookEntry("hook", total = Double.NaN)),
            listOf(married("married-8-8", 8, 8, total = .571),
                hookEntry("hook", total = .5, parts = mapOf("simulatedEnergyCost" to Double.NaN))),
        )
        for (entries in scenarios) {
            val untraced = MaestroJointRanker.craftOrder(request(), entries, null, null).map { it.first.planId }
            val traced = MaestroJointRanker.craftOrder(request(), entries, null, PlanTrace()).map { it.first.planId }
            assertEquals(untraced, traced)
        }
    }

    @Test fun nanValuesRejectWithTheirRealGateCodes() {
        // A NaN total never satisfies the collapse clause's >= comparison, so the hook is rejected
        // for collapsing the clean long blend — not by a fallthrough "filtered" code.
        val longBlend = entry("phrase-blend", total = .966, overlapMs = 70_000,
            parts = mapOf("defaultLongBlend" to 1.0))
        val trace = PlanTrace()
        val ordered = MaestroJointRanker.craftOrder(request(),
            listOf(longBlend, married("married-8-8", 8, 8, total = .571, overlapMs = 40_000),
                hookEntry("hook", total = Double.NaN)), null, trace)
        assertTrue(ordered.none { it.first.choreography?.craft?.move == CraftMove.HOOK_BUILD_DROP })
        assertEquals("dropped:collapse-long-blend", trace.hookDrop.rank)

        val energyTrace = PlanTrace()
        MaestroJointRanker.craftOrder(request(),
            listOf(married("married-8-8", 8, 8, total = .571),
                hookEntry("hook", total = .5, parts = mapOf("simulatedEnergyCost" to Double.NaN))), null, energyTrace)
        assertEquals("dropped:energy-cost", energyTrace.hookDrop.rank)
    }

    @Test fun surveyTraceIsPopulatedThroughExplain() {
        val request = PlannerRequest(1, hookOut(features()), hookIn(features()),
            djLevel = DjLevel.FESTIVAL, positionMs = 20_000)
        val result = PlanSurvey.explain(request)
        assertTrue(result.trace.contains("hook=stage=generated"), result.trace)
    }

    @Test fun traceDetailKeepsThe800CharCap() {
        val trace = PlanTrace()
        trace.hookDrop.stage = "pairs"
        repeat(60) { trace.hookDrop.hit("pair-code-$it") }
        val detail = trace.detail(request())
        assertEquals(800, detail.length)
        assertTrue(detail.contains("hook=stage=pairs"), detail)
    }

    // ---- fixtures (mirroring MarriedBlendTest / MaestroJointRankerTest) ----

    private fun craft(bars: Int, phraseOffset: Int): CraftFeaturesV1 {
        val barMs = 2_400L
        return CraftFeaturesV1(
            barStartMs = List(bars) { it * barMs }, endMs = bars * barMs, phraseOffset = phraseOffset,
            phraseOffset8 = phraseOffset, phraseConfidence = 1f,
            subDb = List(bars) { -20f }, lowMidDb = List(bars) { -22f }, midDb = List(bars) { -24f },
            highDb = List(bars) { -30f },
            rmsDb = List(bars) { -14f }, onsetRate = List(bars) { 4f }, vocal = List(bars) { 0f },
            payoff = List(bars) { 0f },
            coreRmsDb = -14f)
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

    private fun request(): PlannerRequest {
        val beats = (0L until 128_000L step 500).toList()
        fun track(id: String) = TrackAnalysisV3(
            trackId = id, durationMs = 128_000, analysisLevel = AnalysisLevel.FULL,
            bpm = 120.0, gridConfidence = .95f, beatsMs = beats,
            downbeatsMs = beats.filter { it % 2_000 == 0L },
            keyCamelot = "8A", keyConfidence = .9f,
            energyCurve = List(128) { .7f }, vocalPresence50fps = List(6400) { 0f },
            structure = SongStructureV3(),
        )
        return PlannerRequest(
            1, track("a"), track("b"), djLevel = DjLevel.CLUB, positionMs = 0,
            mixEnergy = 50, preferNoStemVariant = true,
        )
    }

    private fun married(id: String, tease: Int, carry: Int, total: Double, overlapMs: Long = 32_000) =
        entry(id, total = total, overlapMs = overlapMs,
            craft = CraftBlend(CraftMove.MARRIED, tease, carry),
            parts = mapOf("bothAudibleBars" to (tease + carry).toDouble(),
                "beforeBars" to tease.toDouble(), "afterBars" to carry.toDouble(),
                "incomingLandingFit" to 1.0))

    private fun hookEntry(id: String, total: Double, parts: Map<String, Double> = emptyMap()) =
        entry(id, total = total, craft = CraftBlend(CraftMove.HOOK_BUILD_DROP, 8, 0), parts = parts)

    private fun entry(
        id: String,
        total: Double,
        craft: CraftBlend? = null,
        parts: Map<String, Double> = emptyMap(),
        technique: DjTechnique = DjTechnique.PHRASE_BLEND,
        overlapMs: Long = 32_000,
    ): Pair<TransitionPlanV1, MaestroJointRanker.CandidateScore> {
        val allParts = mapOf(
            "simulatedEnergyCost" to 0.0, "dualVocalCost" to 0.0, "inLandsOnBar" to 1.0,
            "beforeBars" to 4.0, "afterBars" to 4.0, "incomingLandingFit" to 1.0,
            "bothAudibleBars" to 12.0, "defaultLongBlend" to 0.0, "stitch" to 0.0,
        ) + parts
        val plan = TransitionPlanV1(
            planId = id, generation = 1, outTrackId = "a", inTrackId = "b", djLevel = DjLevel.CLUB,
            geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 200_000, frozenEntryMs = 10_000,
            swapDownbeatMs = 220_000, overlapDurationMs = overlapMs, barDurationMs = 2_000,
            recipeId = "S2", recipeName = "S2",
            choreography = Vc108Choreography(technique, beatMatched = true, craft = craft),
        )
        return plan to MaestroJointRanker.CandidateScore(total = total, fit = total, parts = allParts)
    }
}
