package com.music.bitchord.playback.djmix

import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.BeatSide
import com.music.bitchord.playback.smart.CurveWindow
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.SongMaps
import com.music.bitchord.playback.smart.StemKind
import com.music.bitchord.playback.smart.StemSet
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.choreo.ChoreoCaps
import com.music.bitchord.playback.smart.choreo.ChoreoSessionGlue
import com.music.bitchord.playback.smart.choreo.DjLevel
import com.music.bitchord.playback.smart.choreo.StructureView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.roundToLong

/**
 * P1 #8: CPU-only phones may reuse already-validated cached stems without
 * launching SCNet inference. Cache hits attach; cache misses keep the dry
 * fallback and never start inference.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StemCachedCoverageTest {

    @Test
    fun missingInstrumentalBedStemsReplanBeforeCommitWithActualDryTechnique() {
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val stemCalls = AtomicInteger(0)
        val replans = AtomicInteger(0)
        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { usableAnalysis(it) },
            analysisUpdates = MutableSharedFlow(),
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            canUseStems = { true },
            planSelector = TransitionPlanSelector { input ->
                if (input.preferNoStemVariant) {
                    replans.incrementAndGet()
                    selectedPlan(input, testPlan(), "S2").let { base -> base.copy(
                        transitionPlanV1 = base.transitionPlanV1!!.copy(requiredStems = emptySet(),
                            choreography = com.music.bitchord.djmix.core.contracts.Vc108Choreography(
                                com.music.bitchord.djmix.core.contracts.DjTechnique.BASS_TRADE)),
                    ) }
                } else selectedPlan(input, testPlan(), "C4").let { base -> base.copy(
                    transitionPlanV1 = base.transitionPlanV1!!.copy(hasNoStemVariant = false,
                        requiredStems = setOf(
                            com.music.bitchord.djmix.core.contracts.DeckStemRequirement(DeckTarget.OUT,
                                com.music.bitchord.djmix.core.contracts.StemKind.VOCALS),
                            com.music.bitchord.djmix.core.contracts.DeckStemRequirement(DeckTarget.OUT,
                                com.music.bitchord.djmix.core.contracts.StemKind.OTHER)),
                        choreography = com.music.bitchord.djmix.core.contracts.Vc108Choreography(
                            com.music.bitchord.djmix.core.contracts.DjTechnique.INSTRUMENTAL_BED)),
                ) }
            },
            decodeRegion = ::decodedRegion,
            separateStems = { _, _, _, _, _, _ -> stemCalls.incrementAndGet(); null },
            capabilities = { ChoreoCaps.ALL },
            mainDispatcher = dispatcher,
            fullPreferredWaitMs = 0L,
        )
        try {
            preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.FESTIVAL, 10.0, 8_000))
            val ready = AtomicReferenceLatch().await {
                preparer.state.value?.takeIf { it.state == PrepState.PREPARED || it.lastRefusalReason != null }
            }
            assertNotNull(ready)
            assertEquals(PrepState.PREPARED, ready!!.state)
            assertTrue(stemCalls.get() > 0)
            assertEquals(1, replans.get())
            assertEquals("S2", ready.transitionPlanV1?.recipeId)
            assertEquals(com.music.bitchord.djmix.core.contracts.DjTechnique.BASS_TRADE,
                ready.transitionPlanV1?.choreography?.technique)
            assertEquals("instrumental_bed_stems_unavailable_replanned", ready.timings.fallbackReason)
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun cpuOnlyUsesCachedStemsWithoutLaunchingInference() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val analyses = mapOf("A" to usableAnalysis("A"), "B" to usableAnalysis("B"))
        val allowStems = AtomicBoolean(true)
        val stemCalls = AtomicInteger(0)
        val expectedLog = ConcurrentHashMap<String, Boolean>()

        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { analyses.getValue(it) },
            analysisUpdates = MutableSharedFlow(),
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            canUseStems = { allowStems.get() },
            planSelector = TransitionPlanSelector { input ->
                expectedLog[input.outTrack.id + "->" + input.inTrack.id] = input.stemsExpected
                selectedPlan(input, testPlan(), "S2")
            },
            decodeRegion = ::decodedRegion,
            separateStems = { _, left, _, rate, start, _ ->
                stemCalls.incrementAndGet()
                dummyStems(left.size, rate, start)
            },
            capabilities = { ChoreoCaps.ALL },
            mainDispatcher = dispatcher,
            fullPreferredWaitMs = 0L,
        )
        try {
            // First prep with compute capacity populates canonical stem cache.
            preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB, 10.0, 8_000))
            val first = AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } }
            assertNotNull(first)
            val callsAfterFirst = stemCalls.get()
            assertTrue("first prep must separate", callsAfterFirst > 0)

            // Now CPU-only (compute gate closed) but cache still holds validated stems.
            allowStems.set(false)
            stemCalls.set(0)
            preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB, 10.0, 8_000), force = true)
            val second = AtomicReferenceLatch().await {
                preparer.state.value?.takeIf { it.state == PrepState.PREPARED && it.generation != first!!.generation }
            }
            assertNotNull(second)
            // Selector must see stems expected from cache even though canUseStems is false.
            assertTrue(expectedLog["A->B"] == true)
            // No inference on the cached path; at least one side attached from cache/reuse.
            assertEquals(0, stemCalls.get())
            assertTrue(second!!.outStems != null || second.inStems != null)
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun cpuOnlyDryFallbackOnCacheMissWithoutInference() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val analyses = mapOf("A" to usableAnalysis("A"), "B" to usableAnalysis("B"))
        val stemCalls = AtomicInteger(0)

        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { analyses.getValue(it) },
            analysisUpdates = MutableSharedFlow(),
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            canUseStems = { false },
            planSelector = TransitionPlanSelector { input ->
                assertTrue(input.preferNoStemVariant || !input.stemsExpected)
                selectedPlan(input, testPlan(), "S2")
            },
            decodeRegion = ::decodedRegion,
            separateStems = { _, _, _, _, _, _ ->
                stemCalls.incrementAndGet()
                error("CPU-only cache miss must not start inference")
            },
            capabilities = { ChoreoCaps.ALL },
            mainDispatcher = dispatcher,
            fullPreferredWaitMs = 0L,
        )
        try {
            preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.SUBTLE, 20.0, 8_000))
            val snap = AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } }
            assertNotNull(snap)
            assertEquals(0, stemCalls.get())
            assertNull(snap!!.outStems)
            assertNull(snap.inStems)
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun cpuOnlyPlansAndAttachesQueueCacheCoverageOutsideItsOwnRamCache() {
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val sawExpected = AtomicBoolean(false)
        val attached = AtomicInteger(0)
        val preparer = PairPreparer(
            scope = scope, analysisFor = { usableAnalysis(it) }, analysisUpdates = MutableSharedFlow(),
            canUseStems = { false },
            planSelector = TransitionPlanSelector { input ->
                sawExpected.set(input.stemsExpected)
                selectedPlan(input, testPlan(), "S2")
            },
            decodeRegion = ::decodedRegion,
            separateStems = { _, _, _, _, _, _ -> error("CPU live prep must never compute") },
            cachedStemCoverage = { id, _, start, end ->
                if (id == "A") start >= 110.0 && end <= 200.0 else start >= 0.0 && end <= 90.0
            },
            cachedStemProvider = { _ -> com.music.bitchord.playback.smart.StemProvider { l, _, rate, start ->
                attached.incrementAndGet()
                dummyStems(l.size, rate, start)
            } },
            capabilities = { ChoreoCaps.ALL }, mainDispatcher = dispatcher, fullPreferredWaitMs = 0L,
        )
        try {
            preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB, 10.0, 8_000))
            val ready = AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } }
            assertNotNull(ready)
            assertTrue(sawExpected.get())
            assertTrue(attached.get() > 0)
            assertTrue(ready!!.outStems != null || ready.inStems != null)
        } finally { preparer.release(); scope.cancel() }
    }

    @Test
    fun cpuOnlySingleDeckCacheHitNeverAbandonsNoStemRecipeUnavailableOrRunsInference() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val analyses = mapOf(
            "A" to usableAnalysis("A"),
            "X" to usableAnalysis("X"),
            "B" to usableAnalysis("B"),
        )
        val allowStems = AtomicBoolean(true)
        val stemCalls = AtomicInteger(0)
        val sawNoStemReSelect = AtomicBoolean(false)

        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { analyses.getValue(it) },
            analysisUpdates = MutableSharedFlow(),
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            canUseStems = { allowStems.get() },
            planSelector = TransitionPlanSelector { input ->
                if (!input.preferNoStemVariant && input.stemsExpected && input.inTrack.id == "B") {
                    // Simulate a stem-only recipe requiring both decks when stemsExpected=true.
                    val base = selectedPlan(input, testPlan(), "S2")
                    base.copy(
                        transitionPlanV1 = base.transitionPlanV1!!.copy(hasNoStemVariant = false),
                    )
                } else {
                    if (input.preferNoStemVariant && input.inTrack.id == "B") {
                        sawNoStemReSelect.set(true)
                    }
                    selectedPlan(input, testPlan(), "S2").let {
                        if (input.preferNoStemVariant) {
                            it.copy(
                                transitionPlanV1 = it.transitionPlanV1!!.copy(
                                    requiredStems = emptySet(),
                                    hasNoStemVariant = true,
                                ),
                            )
                        } else it
                    }
                }
            },
            decodeRegion = ::decodedRegion,
            separateStems = { _, left, _, rate, start, _ ->
                stemCalls.incrementAndGet()
                dummyStems(left.size, rate, start)
            },
            capabilities = { ChoreoCaps.ALL },
            mainDispatcher = dispatcher,
            fullPreferredWaitMs = 0L,
        )
        try {
            // Warm cache for A (via A->X), leaving B uncached.
            preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("X", 200.0), DjLevel.CLUB, 10.0, 8_000))
            val first = AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } }
            assertNotNull(first)

            // Switch to CPU-only and prep A->B (single-deck cache hit on A, miss on B).
            allowStems.set(false)
            stemCalls.set(0)
            preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB, 10.0, 8_000), force = true)
            val second = AtomicReferenceLatch().await {
                preparer.state.value?.takeIf {
                    it.inId == "B" && (it.state == PrepState.PREPARED || it.lastRefusalReason != null)
                }
            }
            assertNotNull(second)
            assertEquals("Must reach PREPARED instead of abandoning", PrepState.PREPARED, second!!.state)
            assertFalse(second.lastRefusalReason == RefusalReason.NO_STEM_RECIPE_UNAVAILABLE)
            assertTrue("Must re-run selection with preferNoStemVariant=true", sawNoStemReSelect.get())
            assertEquals("CPU-only cache miss must never launch inference", 0, stemCalls.get())
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    private val requiredPcm = ConcurrentHashMap<String, Pair<Double, Double>>()

    @Test
    fun probeHitsActualCachedWindowInsideCandidateZone() {
        // Fake canonical containment: only the stored [156,172] window answers;
        // the old 24 s tail probe [176,200] would have missed.
        val analysis = usableAnalysis("A", duration = 200.0)
        val lookup = { _: String, _: Int, start: Double, end: Double ->
            if (start >= 156.0 - 1e-9 && end <= 172.0 + 1e-9) dummyStems(100, 8000, start) else null
        }
        assertTrue(
            StemWindowPlanner.hasCachedCoverage(lookup, "A", 8000, 200.0, analysis, isOutgoing = true),
        )
        assertFalse(
            StemWindowPlanner.hasCachedCoverage(lookup, "A", 8000, 200.0, analysis, isOutgoing = false),
        )
    }

    @Test
    fun probeMissesWhenNothingIsCached() {
        val analysis = usableAnalysis("A", duration = 200.0)
        val miss = { _: String, _: Int, _: Double, _: Double -> null }
        assertFalse(
            StemWindowPlanner.hasCachedCoverage(miss, "A", 8000, 200.0, analysis, isOutgoing = true),
        )
        assertFalse(
            StemWindowPlanner.hasCachedCoverage(miss, "A", 8000, 200.0, analysis, isOutgoing = false),
        )
    }

    @Test
    fun hasRequiredKindsRequiresFullWidthArrays() {
        val full = dummyStems(100, 8000, 0.0)
        assertTrue(
            StemWindowPlanner.hasRequiredKinds(full, listOf(StemKind.VOCALS, StemKind.BASS)),
        )
        val short = StemSet(
            8000, 100, 0.0,
            mapOf(StemKind.VOCALS to FloatArray(50)),
            mapOf(StemKind.VOCALS to FloatArray(50)),
            stemCount = 2, confidence = 0.9f,
        )
        assertTrue("empty requirement always holds", StemWindowPlanner.hasRequiredKinds(short, emptyList()))
        assertTrue("short arrays fail", !StemWindowPlanner.hasRequiredKinds(short, listOf(StemKind.VOCALS)))
        assertTrue("null fails", !StemWindowPlanner.hasRequiredKinds(null, listOf(StemKind.BASS)))
    }

    private fun selectedPlan(input: PlanInput, plan: LoopMix.Plan, recipeId: String): SelectedPlan {
        val recipe = requireNotNull(RecipeRegistry.byId(recipeId))
        val bounds = LoopMixSession.decodeRequirements(plan, input.sampleRate, input.outAnalysis, input.inAnalysis, level = input.djLevel)
        requiredPcm[input.outTrack.id] = bounds.outFrom to bounds.outTo
        requiredPcm[input.inTrack.id] = bounds.inFrom to bounds.inTo
        val overlapMs = (LoopMix.Clock(plan).releaseAt * 1_000).roundToLong()
        val exitMs = (plan.out.loopStart * 1_000).roundToLong()
        val v1 = TransitionPlanV1(
            planId = "${input.outTrack.id}-${input.inTrack.id}-${input.machineGeneration}-$recipeId",
            generation = input.machineGeneration,
            outTrackId = input.outTrack.id, inTrackId = input.inTrack.id,
            djLevel = com.music.bitchord.djmix.core.contracts.DjLevel.valueOf(input.djLevel.name),
            geometry = if (plan.outLoops || plan.inLoops) TransitionGeometry.LOOP else TransitionGeometry.BRIDGE,
            frozenExitMs = exitMs, frozenEntryMs = (plan.inn.loopStart * 1_000).roundToLong(),
            swapDownbeatMs = exitMs + overlapMs / 2, overlapDurationMs = overlapMs,
            barDurationMs = (plan.out.beatSec * 4 * 1_000).roundToLong(),
            recipeId = recipe.id, recipeName = recipe.name,
            requiredStems = recipe.requirements.requiredStems,
            hasNoStemVariant = recipe.noStemSteps.isNotEmpty(),
        )
        val prep = ChoreoSessionGlue.Prep(
            plan, null, null, ChoreoCaps.ALL, input.djLevel,
            StructureView.best(input.outSongMap, input.outAnalysis),
            StructureView.best(input.inSongMap, input.inAnalysis),
            "${input.outTrack.id}->${input.inTrack.id}", false, "",
        )
        return SelectedPlan(plan = plan, v2Prep = prep, transitionPlanV1 = v1, frozenRecipe = recipe, pathHint = "v2-native")
    }

    private fun decodedRegion(track: PrepTrack, from: Double, to: Double, rate: Int): LoopRegion {
        val bounds = requireNotNull(requiredPcm[track.id])
        val start = minOf(from, bounds.first)
        val end = maxOf(to, bounds.second)
        val frames = ceil((end - start) * rate).toInt() + 1
        return LoopRegion(FloatArray(frames) { 0.01f }, FloatArray(frames) { 0.01f }, start)
    }

    private fun usableAnalysis(id: String, bpm: Double = 124.0, duration: Double = 200.0): TrackAnalysis {
        val beat = 60.0 / bpm
        val beats = List((duration / beat).toInt() + 1) { it * beat }
        val bars = List((duration / (beat * 4.0)).toInt() + 1) { it * beat * 4.0 }
        val mask = FloatArray((duration * 4.0).toInt()) { 0f }
        return TrackAnalysis(
            trackId = id,
            status = TrackAnalysis.STATUS_READY,
            quality = TrackAnalysis.QUALITY_FULL,
            duration = duration,
            bpm = bpm,
            beatInterval = beat,
            beatConfidence = 0.9,
            key = "C major",
            keyConfidence = 0.9,
            downbeats = bars,
            vocalWindows = listOf(CurveWindow(0.0, 4.0, mask)),
            headBeats = BeatSide(beats.take(128), bars.take(32), bpm, 0.9),
            tailBeats = BeatSide(beats.takeLast(128), bars.takeLast(32), bpm, 0.9),
            introEndTime = 16.0,
            outroStartTime = duration - 24.0,
            contentEndTime = duration - 1.0,
        )
    }

    private fun dummyStems(frames: Int, sampleRate: Int, startSec: Double): StemSet {
        val left = hashMapOf(
            StemKind.VOCALS to FloatArray(frames),
            StemKind.OTHER to FloatArray(frames),
            StemKind.DRUMS to FloatArray(frames),
            StemKind.BASS to FloatArray(frames),
        )
        val right = hashMapOf(
            StemKind.VOCALS to FloatArray(frames),
            StemKind.OTHER to FloatArray(frames),
            StemKind.DRUMS to FloatArray(frames),
            StemKind.BASS to FloatArray(frames),
        )
        return StemSet(sampleRate, frames, startSec, left, right, stemCount = 4, confidence = 0.9f)
    }

    private fun testPlan(): LoopMix.Plan = LoopMix.Plan(
        out = LoopMix.Pick(160.0, 168.0, 4, 0.5, 120.0, 0.0, LoopMix.Check.MASK),
        inn = LoopMix.Pick(8.0, 16.0, 4, 0.5, 120.0, 0.0, LoopMix.Check.MASK),
        fold = 1.0, enterBars = 4, rampBars = 4, exitBars = 4, totalBars = 12,
    )

    private class AtomicReferenceLatch {
        fun <T> await(timeoutMs: Long = 4_000L, predicate: () -> T?): T? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                predicate()?.let { return it }
                Thread.sleep(10)
            }
            return predicate()
        }
    }
}
