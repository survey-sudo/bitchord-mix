package com.music.bitchord.playback.djmix

import androidx.media3.common.MediaItem
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DeckStemRequirement
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel as CoreDjLevel
import com.music.bitchord.djmix.core.contracts.RefusalReason
import com.music.bitchord.djmix.core.contracts.StemKind as CoreStemKind
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.machine.MixEffect
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.MixMachine
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.RendererTier
import com.music.bitchord.djmix.core.machine.PairKey
import com.music.bitchord.djmix.core.recipes.RecipeRegistry
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.loopmix.LoopRegion
import com.music.bitchord.playback.smart.AutomixV2Stems
import com.music.bitchord.playback.smart.BeatSide
import com.music.bitchord.playback.smart.CurveWindow
import com.music.bitchord.playback.smart.BoundaryVocalCurve
import com.music.bitchord.playback.smart.EnergySample
import com.music.bitchord.playback.smart.LegacyTwoStem
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.RawStems
import com.music.bitchord.playback.smart.SongMaps
import com.music.bitchord.playback.smart.StemCache
import com.music.bitchord.playback.smart.StemEngine
import com.music.bitchord.playback.smart.StemKind
import com.music.bitchord.playback.smart.StemProvider
import com.music.bitchord.playback.smart.StemSeparator
import com.music.bitchord.playback.smart.StemSet
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.choreo.AutomixV2Choreo
import com.music.bitchord.playback.smart.choreo.ChoreoCaps
import com.music.bitchord.playback.smart.choreo.ChoreoSessionGlue
import com.music.bitchord.playback.smart.choreo.DjLevel
import com.music.bitchord.playback.smart.choreo.StemAdapter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.math.roundToLong

@OptIn(ExperimentalCoroutinesApi::class)
class PairPreparerTest {

    private val requiredPcm = ConcurrentHashMap<String, Pair<Double, Double>>()

    @Test
    fun planlessRefusalReplansOnFullThroughMachineAndProductionCancellationPath() {
        verifyPlanlessAnalysisUpgrade("replan")
    }

    @Test
    fun planlessRefusalWithoutLeadStaysRefusedOnFull() {
        verifyPlanlessAnalysisUpgrade("no-lead")
    }

    @Test
    fun skippedPlanlessGenerationIsNotRevivedOnFull() {
        verifyPlanlessAnalysisUpgrade("skip")
    }

    @Test
    fun classicAlreadyStartedIsNotRevivedOnFull() {
        verifyPlanlessAnalysisUpgrade("fired")
    }

    private fun verifyPlanlessAnalysisUpgrade(outcome: String) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val worker = Executors.newSingleThreadExecutor()
        val analyses = ConcurrentHashMap(mapOf(
            "A" to usableAnalysis("A").copy(quality = TrackAnalysis.QUALITY_HEAD),
            "B" to usableAnalysis("B"),
        ))
        val position = AtomicLong(10_000L)
        val selections = AtomicInteger()
        val cancelledAnalyses = CopyOnWriteArrayList<String>()
        val starts = CopyOnWriteArrayList<Long>()
        lateinit var preparer: PairPreparer
        val adapter = PrepOnlyDeckAdapter(
            onStart = { effect ->
                starts += effect.generation
                preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB,
                    effect.positionMs / 1000.0, 8_000, machineGeneration = effect.generation,
                    occurrenceToken = effect.pair.occurrenceToken), force = true)
            },
            onCancel = { preparer.cancelPreparation(it) },
        )
        val execution = MixExecutor(adapter)
        preparer = PairPreparer(
            scope = scope, analysisFor = { analyses.getValue(it) }, analysisUpdates = MutableSharedFlow(),
            analysisRunningFor = { it == "A" && analyses.getValue(it).quality != TrackAnalysis.QUALITY_FULL },
            positionSecProvider = { position.get() / 1000.0 },
            canUseStems = { false }, capabilities = { 0 }, fullStructureWaitMs = 0L,
            planSelector = TransitionPlanSelector { input ->
                selections.incrementAndGet()
                if (input.outAnalysis.quality != TrackAnalysis.QUALITY_FULL) SelectedPlan(plan = null,
                    refusalReason = RefusalReason.CHOREOGRAPHY_UNAVAILABLE, fallbackReason = "no-compatible-acoustic-placement")
                else selectedTestPlan(input, testPlan(), "S5")
            },
            decodeRegion = ::decodedRegion, separateStems = { _, _, _, _, _, _ -> null },
            executor = worker, mainDispatcher = Dispatchers.Unconfined, cancelAnalysis = { cancelledAnalyses += it },
        )
        try {
            preparer.attachExecutionBridge(execution)
            val pair = PairKey("A", "B", "slot-1")
            val gen = execution.dispatch(MixEvent.NextKnown(pair, 10_000L, CoreDjLevel.CLUB)).first.generation
            worker.submit {}.get(4, TimeUnit.SECONDS)
            assertTrue(execution.currentState() is MixState.Failed)
            assertEquals(PrepState.IDLE, preparer.state.value?.state)
            assertEquals(1, selections.get())
            assertTrue("Planless cancellation must keep the upgrading analysis in flight", cancelledAnalyses.isEmpty())
            // Same evidence, unrelated updates and progress ticks cannot retry the refused generation.
            preparer.onAnalysisUpdated("A")
            preparer.onAnalysisUpdated("C")
            preparer.onEarlyStemProgress(50.0, 200.0)
            worker.submit {}.get(4, TimeUnit.SECONDS)
            assertEquals(1, selections.get())
            when (outcome) {
                "no-lead" -> position.set(175_000L)
                "skip" -> execution.dispatch(MixEvent.UserSkip)
                "fired" -> preparer.markRunning("A", "B")
            }
            analyses["A"] = usableAnalysis("A")
            repeat(4) { preparer.onAnalysisUpdated("A") }
            worker.submit {}.get(4, TimeUnit.SECONDS)
            worker.submit {}.get(4, TimeUnit.SECONDS) // Drain the fresh pipeline queued by StartPrepare.
            if (outcome == "replan") {
                assertEquals(listOf(gen, gen + 1L), starts)
                assertEquals(2, selections.get())
                assertEquals(gen + 1L, preparer.state.value?.generation)
                assertEquals(PrepState.PREPARED, preparer.state.value?.state)
                val plan = requireNotNull(preparer.state.value?.transitionPlanV1)
                assertEquals(plan.planId, execution.currentState().plan?.planId)
                assertTrue(execution.currentState() is MixState.Preparing)
                repeat(4) { preparer.onAnalysisUpdated("A") }
                worker.submit {}.get(4, TimeUnit.SECONDS)
                assertEquals("Duplicate FULL arrival must not retry", 2, selections.get())
            } else {
                assertEquals(listOf(gen), starts)
                assertEquals(1, selections.get())
                assertEquals(gen, preparer.state.value?.generation)
                assertEquals(if (outcome == "fired") PrepState.RUNNING else PrepState.IDLE, preparer.state.value?.state)
                if (outcome == "no-lead") assertTrue(execution.currentState() is MixState.Failed)
            }
        } finally { preparer.release(); execution.close(); scope.cancel() }
    }

    @Test
    fun timeoutWithNothingInFlightAbandonsButNeverCancelsAnalysisAndLateEvidenceWaitsForFreshGeneration() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val worker = Executors.newSingleThreadExecutor()
        val analyses = ConcurrentHashMap<String, TrackAnalysis>()
        val cancelled = CopyOnWriteArrayList<String>()
        val selected = AtomicInteger()
        val analysisRequests = AtomicInteger()
        val admitted = CopyOnWriteArrayList<String?>()
        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { analyses[it] ?: TrackAnalysis(trackId = it) },
            analysisUpdates = MutableSharedFlow(),
            analysisRunningFor = { false },
            requestAnalysis = { analysisRequests.incrementAndGet() },
            planSelector = TransitionPlanSelector { input ->
                selected.incrementAndGet()
                selectedTestPlan(input, testPlan(), "S5")
            },
            canUseStems = { false }, capabilities = { 0 },
            decodeRegion = ::decodedRegion,
            separateStems = { _, _, _, _, _, _ -> null },
            executor = worker,
            mainDispatcher = Dispatchers.Unconfined,
            fullStructureWaitMs = 0L,
            analysisWaitTimeoutMs = 30L,
            cancelAnalysis = { cancelled += it },
            setAnalysisPair = { _, _, occurrence -> admitted += occurrence },
        )
        val request = PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB,
            10.0, 8_000, machineGeneration = 1L, occurrenceToken = "slot-1")
        try {
            preparer.trigger(request)
            assertNotNull(AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.IDLE } })
            worker.submit {}.get(4L, TimeUnit.SECONDS)
            assertTrue("an analysis timeout must not throw away the analysis the retry needs", cancelled.isEmpty())
            assertEquals(RefusalReason.WAITING_ON_ANALYSIS, preparer.state.value?.lastRefusalReason)
            assertEquals(PrepState.IDLE, preparer.state.value?.state)
            repeat(20) { preparer.onEarlyStemProgress(50.0 + it, 200.0) }
            worker.submit {}.get(4L, TimeUnit.SECONDS)
            assertEquals("ticks cannot restart the abandoned machine generation", 2, analysisRequests.get())
            analyses["A"] = usableAnalysis("A")
            analyses["B"] = usableAnalysis("B")
            preparer.onAnalysisUpdated("A")
            worker.submit {}.get(4L, TimeUnit.SECONDS)
            assertEquals("late old evidence must not resurrect an abandoned generation", 0, selected.get())
            preparer.trigger(request.copy(machineGeneration = 2L))
            worker.submit {}.get(4L, TimeUnit.SECONDS)
            assertEquals(PrepState.PREPARED, preparer.state.value?.state)
            assertEquals(2L, preparer.state.value?.generation)
            assertEquals(1, selected.get())
            // Same IDs, new queue occurrence: admission must not deduplicate this preparation.
            preparer.trigger(request.copy(machineGeneration = 3L, occurrenceToken = "slot-2"))
            worker.submit {}.get(4L, TimeUnit.SECONDS)
            assertEquals(3L, preparer.state.value?.generation)
            assertEquals(listOf("slot-1", "slot-1", "slot-2"), admitted)
            assertEquals(2, selected.get())
        } finally { preparer.release(); scope.cancel() }
    }

    @Test
    fun analysisWaitExtendsWhileAnalysisIsInFlightWithRunwayAndNeverCancelsIt() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val worker = Executors.newSingleThreadExecutor()
        val analyses = ConcurrentHashMap<String, TrackAnalysis>()
        val cancelled = CopyOnWriteArrayList<String>()
        val waits = CopyOnWriteArrayList<Map<String, Any?>>()
        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { analyses[it] ?: TrackAnalysis(trackId = it) },
            analysisUpdates = MutableSharedFlow(),
            analysisRunningFor = { true },
            planSelector = TransitionPlanSelector { input -> selectedTestPlan(input, testPlan(), "S5") },
            canUseStems = { false }, capabilities = { 0 },
            decodeRegion = ::decodedRegion,
            separateStems = { _, _, _, _, _, _ -> null },
            executor = worker,
            mainDispatcher = Dispatchers.Unconfined,
            fullStructureWaitMs = 0L,
            analysisWaitTimeoutMs = 30L,
            cancelAnalysis = { cancelled += it },
            telemetryEvent = { name, fields -> if (name == "mix.prep.analysis_wait") waits += fields },
        )
        try {
            preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB,
                10.0, 8_000, machineGeneration = 1L, occurrenceToken = "slot-1"))
            // Several wait periods elapse; the song has 190 s left and both analyses are in flight.
            assertNotNull(AtomicReferenceLatch().await { if (waits.size >= 3) waits.size else null })
            worker.submit {}.get(4L, TimeUnit.SECONDS)
            assertTrue("every elapsed wait extended", waits.all { it["extended"] == true })
            assertEquals("still waiting, not abandoned", PrepState.ANALYZING, preparer.state.value?.state)
            assertTrue("in-flight analysis must never be cancelled by the wait", cancelled.isEmpty())
            // The analysis lands: the very same generation proceeds to a prepared pair.
            analyses["A"] = usableAnalysis("A")
            analyses["B"] = usableAnalysis("B")
            preparer.onAnalysisUpdated("A")
            val ready = AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } }
            assertNotNull("a pair whose analysis landed late must still prepare", ready)
            assertEquals(1L, ready!!.generation)
        } finally { preparer.release(); scope.cancel() }
    }

    @Test
    fun analysisWaitContinuationRequiresInFlightAnalysisForEveryUnusableTrackAndRunway() {
        val enough = PairPreparer.ANALYSIS_WAIT_MIN_RUNWAY_MS + 1L
        // Both unusable and both in flight with runway: keep waiting.
        assertTrue(PairPreparer.analysisWaitShouldContinue(false, false, true, true, enough))
        // One usable, the other unusable and in flight: keep waiting.
        assertTrue(PairPreparer.analysisWaitShouldContinue(true, false, false, true, enough))
        // The unusable one is not in flight: nothing is progressing, the wait is over.
        assertFalse(PairPreparer.analysisWaitShouldContinue(true, false, true, false, enough))
        assertFalse(PairPreparer.analysisWaitShouldContinue(false, false, true, false, enough))
        // Both usable is not an analysis wait at all.
        assertFalse(PairPreparer.analysisWaitShouldContinue(true, true, true, true, enough))
        // No runway left for any blend: abandon even though analysis is progressing.
        assertFalse(PairPreparer.analysisWaitShouldContinue(false, false, true, true,
            PairPreparer.ANALYSIS_WAIT_MIN_RUNWAY_MS))
    }

    @Test
    fun placementRefusalDoesNotDiscardUsableAnalysis() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val worker = Executors.newSingleThreadExecutor()
        val refreshes = AtomicInteger()
        val preparer = PairPreparer(
            scope = scope, analysisFor = { usableAnalysis(it) }, analysisUpdates = MutableSharedFlow(),
            planSelector = TransitionPlanSelector { SelectedPlan(plan = null,
                refusalReason = RefusalReason.CHOREOGRAPHY_UNAVAILABLE, fallbackReason = "no-compatible-acoustic-placement") },
            decodeRegion = { _, _, _, _ -> null }, separateStems = { _, _, _, _, _, _ -> null },
            executor = worker, mainDispatcher = Dispatchers.Unconfined,
            forceReanalysis = { refreshes.incrementAndGet(); true }, fullStructureWaitMs = 0L,
        )
        try {
            preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.FESTIVAL, 10.0))
            worker.submit {}.get(4L, TimeUnit.SECONDS)
            assertEquals(0, refreshes.get())
            assertTrue(preparer.state.value?.outAnalysis?.isUsable == true)
            assertTrue(preparer.state.value?.inAnalysis?.isUsable == true)
        } finally { preparer.release(); scope.cancel() }
    }

    @Test
    fun floorIsReservedBeforeTheStemPrefetchAndHeldThroughPlanningUntilPrepared() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val worker = Executors.newSingleThreadExecutor()
        val planning = CountDownLatch(1)
        val finishPlanning = CountDownLatch(1)
        val reservedAtPrefetch = AtomicBoolean(false)
        lateinit var preparer: PairPreparer
        preparer = PairPreparer(
            scope = scope, analysisFor = { usableAnalysis(it) }, analysisUpdates = MutableSharedFlow(),
            requestPairStemPrefetch = { reservedAtPrefetch.set(preparer.floorReserved()) },
            planSelector = TransitionPlanSelector { input ->
                planning.countDown()
                assertTrue(finishPlanning.await(4, TimeUnit.SECONDS))
                selectedTestPlan(input, testPlan(), "S5")
            },
            canUseStems = { false }, capabilities = { 0 },
            decodeRegion = ::decodedRegion, separateStems = { _, _, _, _, _, _ -> null },
            executor = worker, mainDispatcher = Dispatchers.Unconfined, fullStructureWaitMs = 0L,
        )
        try {
            preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB,
                10.0, 8_000, machineGeneration = 1L, occurrenceToken = "slot-1"))
            assertTrue(planning.await(4, TimeUnit.SECONDS))
            assertTrue("the stem prefetch is requested only after the floor is reserved", reservedAtPrefetch.get())
            assertTrue("planning is inside the span stems must stay out of", preparer.floorReserved())
            finishPlanning.countDown()
            assertNotNull(AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } })
            assertFalse("a PREPARED floor releases the cores to stems", preparer.floorReserved())
        } finally { finishPlanning.countDown(); preparer.release(); scope.cancel() }
        assertFalse(preparer.floorReserved())
    }

    @Test
    fun anAbandonedPreparationDoesNotHoldStemsOff() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val worker = Executors.newSingleThreadExecutor()
        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { TrackAnalysis(trackId = it) },
            analysisUpdates = MutableSharedFlow(),
            analysisRunningFor = { false },
            planSelector = TransitionPlanSelector { input -> selectedTestPlan(input, testPlan(), "S5") },
            canUseStems = { false }, capabilities = { 0 },
            decodeRegion = ::decodedRegion, separateStems = { _, _, _, _, _, _ -> null },
            executor = worker, mainDispatcher = Dispatchers.Unconfined,
            fullStructureWaitMs = 0L, analysisWaitTimeoutMs = 30L,
        )
        try {
            preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB,
                10.0, 8_000, machineGeneration = 1L, occurrenceToken = "slot-1"))
            assertNotNull(AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.IDLE } })
            assertFalse("a refused or timed-out preparation must not silence stems", preparer.floorReserved())
        } finally { preparer.release(); scope.cancel() }
    }

    @Test
    fun abandonedGenerationReleasesItsFloorBeforeIdleIsVisible() {
        // Bounded trace: a spinning reader records (generation, state, floorReserved)
        // transitions and counts every observation of IDLE for the current generation while
        // its floor is still reserved. StateFlow publishes the value before waking collectors,
        // so releasing the floor from the collector alone makes that observation a scheduling
        // window; releasing before publication makes it impossible. The trace also separates
        // that transient window from a leaked reservation, which would still hold after the
        // bounded spin ends (asserted via floorReserved() once IDLE has settled below).
        val cycles = 40
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val worker = Executors.newSingleThreadExecutor()
        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { TrackAnalysis(trackId = it) },
            analysisUpdates = MutableSharedFlow(),
            analysisRunningFor = { false },
            planSelector = TransitionPlanSelector { input -> selectedTestPlan(input, testPlan(), "S5") },
            canUseStems = { false }, capabilities = { 0 },
            decodeRegion = ::decodedRegion, separateStems = { _, _, _, _, _, _ -> null },
            executor = worker, mainDispatcher = Dispatchers.Unconfined,
            fullStructureWaitMs = 0L, analysisWaitTimeoutMs = 30L,
        )
        try {
            for (gen in 1L..cycles.toLong()) {
                val trace = CopyOnWriteArrayList<String>()
                val violations = AtomicInteger()
                val stop = AtomicBoolean(false)
                val reader = Thread {
                    var last = ""
                    var spins = 0L
                    while (!stop.get() && spins < 20_000_000L) {
                        spins++
                        val pair = preparer.state.value
                        if (pair != null && pair.generation == gen) {
                            val reserved = preparer.floorReserved()
                            val entry = "gen=$gen state=${pair.state} floorReserved=$reserved"
                            if (entry != last) {
                                if (trace.size < 128) trace.add(entry)
                                last = entry
                            }
                            if (pair.state == PrepState.IDLE && reserved) violations.incrementAndGet()
                        }
                    }
                }
                reader.start()
                preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB,
                    10.0, 8_000, machineGeneration = gen, occurrenceToken = "slot-$gen"))
                assertNotNull(AtomicReferenceLatch().await {
                    preparer.state.value?.takeIf { it.generation == gen && it.state == PrepState.IDLE }
                })
                stop.set(true)
                reader.join(4_000)
                assertEquals("IDLE(gen=$gen) observed with its floor still reserved; trace=$trace",
                    0, violations.get())
                assertFalse("floor for gen=$gen must be released once IDLE has settled",
                    preparer.floorReserved())
            }
        } finally { preparer.release(); scope.cancel() }
    }

    @Test
    fun staleGenerationReleaseDoesNotDropNewerReservation() {
        val owner = Any()
        try {
            PrepPriority.reserveFloor(owner, 1L)
            PrepPriority.reserveFloor(owner, 2L)
            PrepPriority.releaseFloor(owner, 1L)
            assertTrue("a stale generation's release must not drop the newer reservation",
                PrepPriority.floorReservedBy(owner))
            PrepPriority.releaseFloor(owner, 2L)
            assertFalse(PrepPriority.floorReservedBy(owner))
        } finally { PrepPriority.releaseFloor(owner) }
    }

    @Test
    fun staleFloorRestoreDoesNotResurrectOverNewerReservation() {
        // Deterministic replay, in program order, of the CAS-failure restore race: generation 1
        // pre-releases before its terminal CAS, loses the CAS, and its restore runs only after
        // generation 2's trigger has reserved. An unconditional reserve there (the v1 restore)
        // overwrites the held generation 2 with 1; generation 2's guarded release then misses
        // the entry and the floor leaks until the 120 s reservation expiry. The monotonic
        // reserve must leave generation 2 held, and its release must clear the floor.
        val owner = Any()
        try {
            PrepPriority.reserveFloor(owner, 1L)
            PrepPriority.releaseFloor(owner, 1L)
            PrepPriority.reserveFloor(owner, 2L)
            PrepPriority.reserveFloorIfNotStale(owner, 1L)
            assertTrue("the newer reservation must survive a stale restore",
                PrepPriority.floorReservedBy(owner))
            PrepPriority.releaseFloor(owner, 2L)
            assertFalse("no stale generation may remain held after the newer release",
                PrepPriority.floorReservedBy(owner))
            // Advancing is allowed: a late collector for generation 3 heals a missing hold.
            PrepPriority.reserveFloorIfNotStale(owner, 3L)
            assertTrue(PrepPriority.floorReservedBy(owner))
            PrepPriority.releaseFloor(owner, 3L)
            assertFalse(PrepPriority.floorReservedBy(owner))
        } finally { PrepPriority.releaseFloor(owner) }
    }

    @Test
    fun supersededPipelineNeverLeaksTheFloor() {
        // Each cycle the first generation's pipeline is superseded by the second trigger while
        // it is still in flight; its abandon then races the newer generation's publication on
        // the worker thread (CAS-failure restore and the lagging floor collector both run late
        // here). If either resurrects the stale generation over the newer hold, the newer
        // guarded release misses and floorReserved() stays true long past the terminal publish
        // (bounded spin below, far under the 120 s expiry that would otherwise hide the leak).
        // Triggers stay on this thread, as in production; only the pipeline races them.
        val cycles = 80
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val worker = Executors.newSingleThreadExecutor()
        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { TrackAnalysis(trackId = it) },
            analysisUpdates = MutableSharedFlow(),
            analysisRunningFor = { false },
            planSelector = TransitionPlanSelector { input -> selectedTestPlan(input, testPlan(), "S5") },
            canUseStems = { false }, capabilities = { 0 },
            decodeRegion = ::decodedRegion, separateStems = { _, _, _, _, _, _ -> null },
            executor = worker, mainDispatcher = Dispatchers.Unconfined,
            fullStructureWaitMs = 0L, analysisWaitTimeoutMs = 30L,
        )
        try {
            fun request(gen: Long) = PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB,
                10.0, 8_000, machineGeneration = gen, occurrenceToken = "slot-$gen")
            for (cycle in 1..cycles) {
                val genA = 2L * cycle - 1
                val genB = 2L * cycle
                preparer.trigger(request(genA))
                preparer.trigger(request(genB))
                assertNotNull("cycle $cycle never published IDLE for generation $genB",
                    AtomicReferenceLatch().await {
                        preparer.state.value?.takeIf { it.generation == genB && it.state == PrepState.IDLE }
                    })
                var spins = 0L
                while (preparer.floorReserved() && spins < 2_000_000L) spins++
                assertFalse("cycle $cycle leaked the floor after IDLE(gen=$genB)",
                    preparer.floorReserved())
            }
        } finally { preparer.release(); scope.cancel() }
    }

    @Test
    fun nativeDryPlansBypassCatalogStemGatesButRealStemRequirementsRemainBinding() {
        // The first case is a genuine native dry arrangement. The second is an independently
        // selected dry alternative; it must not be represented as an F1 stemless rewrite.
        // The last case deliberately returns a required-stem arrangement even though the input
        // asks for dry work. That arrangement is not executable and must be refused.
        for ((native, needsStems, recipeId) in listOf(
            Triple(true, false, "F1"),
            Triple(false, false, "S2"),
            Triple(true, true, "F1"),
        )) {
            val scheduler = TestCoroutineScheduler()
            val dispatcher = StandardTestDispatcher(scheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val analyses = mapOf("A" to usableAnalysis("A"), "B" to usableAnalysis("B"))
            val selected = AtomicBoolean(false)
            val preparer = PairPreparer(
                scope = scope,
                analysisFor = { analyses.getValue(it) },
                analysisUpdates = MutableSharedFlow(),
                canUseStems = { false },
                capabilities = { ChoreoCaps.ALL },
                songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
                planSelector = TransitionPlanSelector { input ->
                    assertFalse(input.stemsExpected)
                    assertTrue(input.preferNoStemVariant)
                    selected.set(true)
                    val selection = selectedTestPlan(input, testPlan(), recipeId)
                    selection.copy(transitionPlanV1 = selection.transitionPlanV1!!.let { v1 ->
                        v1.copy(recipeParams = if (native) mapOf("clubEngine" to 1.0) else emptyMap(),
                            requiredStems = if (needsStems) v1.requiredStems else emptySet(),
                            hasNoStemVariant = if (needsStems) false else v1.hasNoStemVariant)
                    })
                },
                decodeRegion = ::decodedRegion,
                separateStems = { _, _, _, _, _, _ -> error("Unavailable live stems must not start inference") },
                mainDispatcher = dispatcher,
                fullPreferredWaitMs = 0L,
            )
            try {
                preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.FESTIVAL, 10.0, 8_000))
                val terminal = AtomicReferenceLatch().await {
                    preparer.state.value?.takeIf { it.state == PrepState.PREPARED || it.lastRefusalReason != null }
                }
                assertTrue(selected.get())
                assertNotNull("native=$native needsStems=$needsStems recipe=$recipeId", terminal)
                if (native && needsStems) {
                    assertEquals("required stems cannot be rewritten as dry work", PrepState.IDLE, terminal!!.state)
                    assertEquals("the selected stem arrangement remains identified", recipeId, terminal.transitionPlanV1?.recipeId)
                    assertTrue("required stems must produce a typed refusal", terminal.lastRefusalReason != null)
                    assertFalse("a refused stem arrangement must not claim a dry session", terminal.useNoStemVariant)
                } else {
                    assertEquals("native=$native needsStems=$needsStems recipe=$recipeId", PrepState.PREPARED, terminal!!.state)
                    assertEquals("native=$native needsStems=$needsStems recipe=$recipeId", !native, terminal.useNoStemVariant)
                    assertEquals(recipeId, terminal.transitionPlanV1?.recipeId)
                    assertEquals(0L, terminal.timings.stemMsOut)
                    assertEquals(0L, terminal.timings.stemMsIn)
                }
            } finally {
                preparer.release()
                scope.cancel()
            }
        }
    }

    private fun selectedPlan(input: PlanInput, plan: LoopMix.Plan, prep: ChoreoSessionGlue.Prep, recipeId: String): SelectedPlan {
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
            djLevel = CoreDjLevel.valueOf(input.djLevel.name),
            mixEnergy = input.mixEnergy,
            geometry = if (plan.outLoops || plan.inLoops) TransitionGeometry.LOOP else TransitionGeometry.BRIDGE,
            frozenExitMs = exitMs, frozenEntryMs = (plan.inn.loopStart * 1_000).roundToLong(),
            swapDownbeatMs = exitMs + overlapMs / 2, overlapDurationMs = overlapMs,
            barDurationMs = (plan.out.beatSec * 4 * 1_000).roundToLong(),
            recipeId = recipe.id, recipeName = recipe.name,
            requiredStems = recipe.requirements.requiredStems,
            hasNoStemVariant = recipe.noStemSteps.isNotEmpty(),
        )
        return SelectedPlan(plan = plan, v2Prep = prep, transitionPlanV1 = v1, frozenRecipe = recipe, pathHint = "v2-native")
    }

    /** Include exact handover/tail requirements, not just a truncated padded-window length. */
    private fun decodedRegion(track: PrepTrack, from: Double, to: Double, rate: Int): LoopRegion {
        val bounds = requireNotNull(requiredPcm[track.id])
        val start = minOf(from, bounds.first)
        val end = maxOf(to, bounds.second)
        val frames = ceil((end - start) * rate).toInt() + 1
        return LoopRegion(FloatArray(frames) { 0.01f }, FloatArray(frames) { 0.01f }, start)
    }

    @Test
    fun energyChangeReplansUncommittedPairWithinSameLegacyLevelAndFreezesArmedAndRunning() {
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val energies = CopyOnWriteArrayList<Int>()
        val decodeCalls = AtomicInteger()
        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { usableAnalysis(it) },
            analysisUpdates = MutableSharedFlow(),
            songMapFor = { id, analysis -> SongMaps.fromAnalysis(id, analysis) },
            canUseStems = { false },
            capabilities = { ChoreoCaps.ALL },
            planSelector = TransitionPlanSelector { input ->
                energies += input.mixEnergy
                selectedTestPlan(input, testPlan(), "S1")
            },
            decodeRegion = { track, from, to, rate ->
                decodeCalls.incrementAndGet()
                decodedRegion(track, from, to, rate)
            },
            separateStems = { _, _, _, _, _, _ -> error("No-stem energy test") },
            mainDispatcher = dispatcher,
            fullPreferredWaitMs = 0L,
        )
        val request = PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB, 10.0, 8_000, mixEnergy = 40)
        try {
            preparer.trigger(request)
            val first = requireNotNull(AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } })
            assertEquals(40, first.mixEnergy)
            assertEquals(40, first.transitionPlanV1!!.mixEnergy)
            val initialDecodes = decodeCalls.get()
            assertEquals(2, initialDecodes)
            preparer.invalidate("energy changed")
            preparer.trigger(request.copy(mixEnergy = 52))
            val second = requireNotNull(AtomicReferenceLatch().await {
                preparer.state.value?.takeIf { it.state == PrepState.PREPARED && it.generation > first.generation }
            })
            assertEquals(listOf(40, 52), energies.toList())
            assertEquals(52, second.mixEnergy)
            assertEquals(52, second.transitionPlanV1!!.mixEnergy)
            assertEquals("Energy replan must retain cached PCM", initialDecodes, decodeCalls.get())
            assertNull(preparer.snapshotFor("A", "B", DjLevel.CLUB, 40))
            assertSame(second, preparer.snapshotFor("A", "B", DjLevel.CLUB, 52))

            preparer.markArmed("A", "B")
            val armed = preparer.state.value
            preparer.trigger(request.copy(mixEnergy = 59), force = true)
            assertSame(armed, preparer.state.value)
            preparer.markRunning("A", "B")
            val running = preparer.state.value
            preparer.trigger(request.copy(djLevel = DjLevel.FESTIVAL, mixEnergy = 90), force = true)
            assertSame(running, preparer.state.value)
            assertEquals(listOf(40, 52), energies.toList())
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun boundaryScnetUsesMixtureRelativeSnrAndKeepsFallbackWhenUnavailable() {
        val rate = 8_001
        val vocal = FloatArray(rate) { 0.01f } // -40 dBFS vocal
        val dry = FloatArray(rate) { 0.05f } // -26 dBFS mix -> -14 dB SNR -> ~0.50
        val stems = StemSet(rate, vocal.size, 0.0, mapOf(StemKind.VOCALS to vocal), mapOf(StemKind.VOCALS to vocal), 4, 1f)
        val measured = requireNotNull(BoundaryVocalCurve.measure(stems, dry, dry))
        assertEquals(50, measured.values.size)
        measured.values.forEach { assertEquals(0.50, it.toDouble(), 0.02) }
        val silence = FloatArray(rate)
        val silentStems = StemSet(rate, rate, 0.0, mapOf(StemKind.VOCALS to silence), mapOf(StemKind.VOCALS to silence), 4, 1f)
        assertTrue(requireNotNull(BoundaryVocalCurve.measure(silentStems, dry, dry)).values.all { it == 0f })
        val baseline = usableAnalysis("A", duration = 60.0)
        assertSame(baseline, BoundaryVocalCurve.refine(baseline, allowed = false) { _, _ -> error("Absent SCNet must not run") })
        assertSame(baseline, BoundaryVocalCurve.refine(baseline, allowed = true) { _, _ -> error("SCNet unavailable") })
    }

    @Test
    fun boundaryScnetOverlayUpdatesAllVocalViewsAndKeepsWindowsBounded() {
        val baseline = usableAnalysis("A", duration = 60.0).copy(
            vocalPresence50fps = List(3_000) { 0.8f },
            energyCurve = listOf(EnergySample(10.0, 1.0), EnergySample(26.0, 1.0), EnergySample(40.0, 1.0)),
        )
        val refined = BoundaryVocalCurve.refine(baseline, allowed = true) { from, to ->
            CurveWindow(from, 50.0, FloatArray(((to - from) * 50).toInt()) { if (from == 0.0) 0.25f else 0.75f })
        }
        assertEquals(0.25f, refined.vocalPresence50fps[500])
        assertEquals(0.8f, refined.vocalPresence50fps[1_300])
        assertEquals(0.75f, refined.vocalPresence50fps[2_000])
        assertTrue(refined.vocalPresence50fps.subList(0, 1_200).all { it == 0.25f })
        assertTrue(refined.vocalPresence50fps.subList(1_400, 3_000).all { it == 0.75f })
        assertEquals(refined.vocalPresence50fps, refined.vocalWindows.single().values.toList())
        assertEquals(
            com.music.bitchord.playback.smart.VocalPresence.toVocalActivityMask(refined.vocalWindows, refined.energyCurve),
            refined.vocalActivityMask,
        )
        for (duration in listOf(8.0, 32.0, 33.0, 44.0, 60.0, 600.0)) {
            val windows = BoundaryVocalCurve.windows(duration)
            assertTrue(windows.all { (from, to) -> from >= 0.0 && to <= duration && to - from <= 32.0 })
            if (duration <= 44.0) {
                assertEquals(0.0, windows.first().first, 0.0)
                assertEquals(duration, windows.last().second, 0.0)
                if (windows.size == 2) assertTrue(windows.first().second >= windows.last().first)
            }
        }
    }

    @Test
    fun unusableAnalysisExceptionsAndThermalRefusalClearStandalonePreparation() {
        for (failure in listOf("unusable", "throws", "thermal")) {
            val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val preparer = PairPreparer(
                scope = scope,
                analysisFor = { TrackAnalysis(trackId = it, status = TrackAnalysis.STATUS_READY) },
                analysisUpdates = MutableSharedFlow(),
                requestAnalysis = { if (failure == "throws") error("analysis failed") },
                planSelector = TransitionPlanSelector { error("Refused analysis must never reach planning") },
                decodeRegion = { _, _, _, _ -> error("Refused analysis must never decode") },
                separateStems = { _, _, _, _, _, _ -> error("Refused analysis must never separate") },
                songMapFor = { _, _ -> null },
                thermalStatus = { if (failure == "thermal") android.os.PowerManager.THERMAL_STATUS_SEVERE else null },
                mainDispatcher = dispatcher,
            )
            try {
                preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB, 10.0, 8_000))
                val terminal = requireNotNull(AtomicReferenceLatch().await {
                    preparer.state.value?.takeIf { it.state == PrepState.IDLE }
                })
                assertEquals("$failure must clear standalone progress", PrepState.IDLE, terminal.state)
                assertEquals(
                    if (failure == "thermal") RefusalReason.THERMAL_THROTTLED else RefusalReason.WAITING_ON_ANALYSIS,
                    terminal.lastRefusalReason,
                )
                assertTrue(terminal.timings.fallbackReason.isNotBlank())
            } finally {
                preparer.release()
                scope.cancel()
                PrepThermalGate.shouldPause(null)
            }
        }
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

    private fun dummyStems(frames: Int, sampleRate: Int, startSec: Double, count: Int = 4): StemSet {
        val left = hashMapOf(
            StemKind.VOCALS to FloatArray(frames),
            StemKind.OTHER to FloatArray(frames),
        )
        val right = hashMapOf(
            StemKind.VOCALS to FloatArray(frames),
            StemKind.OTHER to FloatArray(frames),
        )
        if (count >= 4) {
            left[StemKind.DRUMS] = FloatArray(frames)
            left[StemKind.BASS] = FloatArray(frames)
            right[StemKind.DRUMS] = FloatArray(frames)
            right[StemKind.BASS] = FloatArray(frames)
        }
        return StemSet(sampleRate, frames, startSec, left, right, stemCount = count, confidence = 0.9f)
    }

    private fun testPlan(outStart: Double = 160.0, inStart: Double = 8.0): LoopMix.Plan = LoopMix.Plan(
        out = LoopMix.Pick(outStart, outStart + 8.0, 4, 0.5, 120.0, 0.0, LoopMix.Check.MASK),
        inn = LoopMix.Pick(inStart, inStart + 8.0, 4, 0.5, 120.0, 0.0, LoopMix.Check.MASK),
        fold = 1.0, enterBars = 4, rampBars = 4, exitBars = 4, totalBars = 12,
    )

    @Test
    fun waitsForFullThenPlansWhenAnalysisArrivesStopsOrTimesOut() {
        for (completion in listOf("full", "stopped", "timeout")) {
            val scheduler = TestCoroutineScheduler()
            val dispatcher = StandardTestDispatcher(scheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val worker = Executors.newSingleThreadExecutor()
            val fullOut = usableAnalysis("A", bpm = 120.0)
            val headOut = fullOut.copy(quality = TrackAnalysis.QUALITY_HEAD)
            val analyses = ConcurrentHashMap(mapOf(
                "A" to if (completion == "timeout") TrackAnalysis(trackId = "A") else headOut,
                "B" to usableAnalysis("B", bpm = 120.0),
            ))
            val running = AtomicBoolean(true)
            val plannedQualities = CopyOnWriteArrayList<String>()
            val preparer = PairPreparer(
                scope = scope,
                analysisFor = { analyses.getValue(it) },
                analysisUpdates = MutableSharedFlow(),
                analysisRunningFor = { it == "A" && running.get() },
                canUseStems = { false },
                capabilities = { 0 },
                songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
                planSelector = TransitionPlanSelector { input ->
                    plannedQualities += input.outAnalysis.quality
                    selectedTestPlan(input, testPlan(), "S5")
                },
                decodeRegion = ::decodedRegion,
                separateStems = { _, _, _, _, _, _ -> error("No-stem plan") },
                mainDispatcher = dispatcher,
                executor = worker,
                fullStructureWaitMs = 100L,
            )
            try {
                preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB, 10.0, 8_000))
                worker.submit {}.get(4, TimeUnit.SECONDS)
                if (completion == "timeout") {
                    analyses["A"] = headOut
                    preparer.onAnalysisUpdated("A")
                    worker.submit {}.get(4, TimeUnit.SECONDS)
                }
                scheduler.runCurrent()
                assertEquals(PrepState.ANALYZING, preparer.state.value?.state)
                assertTrue(plannedQualities.isEmpty())
                scheduler.advanceTimeBy(90L)
                preparer.onAnalysisUpdated("A")
                worker.submit {}.get(4, TimeUnit.SECONDS)
                assertTrue(plannedQualities.isEmpty())

                when (completion) {
                    "full" -> {
                        analyses["A"] = fullOut
                        preparer.onAnalysisUpdated("A")
                    }
                    "stopped" -> {
                        running.set(false)
                        preparer.onAnalysisUpdated("A")
                    }
                    "timeout" -> {
                        scheduler.advanceTimeBy(10L)
                        scheduler.runCurrent()
                    }
                }
                worker.submit {}.get(4, TimeUnit.SECONDS)
                assertEquals(listOf(if (completion == "full") TrackAnalysis.QUALITY_FULL else TrackAnalysis.QUALITY_HEAD), plannedQualities)
                assertEquals(PrepState.PREPARED, preparer.state.value?.state)

                scheduler.advanceTimeBy(100L)
                scheduler.runCurrent()
                worker.submit {}.get(4, TimeUnit.SECONDS)
                assertEquals(1, plannedQualities.size)
            } finally {
                preparer.release()
                scope.cancel()
            }
        }
    }

    @Test
    fun fullWaitNeverExceedsPlanlessDeadline() {
        val planlessDeadlineMs = com.music.bitchord.djmix.core.machine.MixMachineConfig.DEFAULT.planlessPrepDeadlineMs
        val maxWaitBoundaryMs = planlessDeadlineMs - 8_000L
        for (arrivalMs in listOf(maxWaitBoundaryMs - 1_000L, maxWaitBoundaryMs)) {
            val scheduler = TestCoroutineScheduler()
            val dispatcher = StandardTestDispatcher(scheduler)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val worker = Executors.newSingleThreadExecutor()
            val analysis = ConcurrentHashMap(mapOf("A" to TrackAnalysis(trackId = "A"), "B" to usableAnalysis("B")))
            val execution = MixExecutor(PrepOnlyDeckAdapter())
            val preparer = PairPreparer(
                scope = scope,
                analysisFor = { analysis.getValue(it) },
                analysisUpdates = MutableSharedFlow(),
                analysisRunningFor = { it == "A" },
                canUseStems = { false },
                capabilities = { 0 },
                planSelector = TransitionPlanSelector { selectedTestPlan(it, testPlan(), "S5") },
                decodeRegion = ::decodedRegion,
                separateStems = { _, _, _, _, _, _ -> error("No-stem plan") },
                mainDispatcher = dispatcher,
                nowMs = { scheduler.currentTime },
                executor = worker,
            )
            try {
                preparer.attachExecutionBridge(execution)
                val gen = execution.dispatch(MixEvent.NextKnown(PairKey("A", "B"), 10_000L, CoreDjLevel.CLUB)).first.generation
                execution.dispatch(MixEvent.Tick(10_000L, true, elapsedMs = 0L))
                preparer.trigger(PrepRequest(
                    PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB, 10.0,
                    sampleRate = 8_000, machineGeneration = gen,
                ))
                worker.submit {}.get(4, TimeUnit.SECONDS)
                assertEquals(PrepState.ANALYZING, preparer.state.value?.state)

                scheduler.advanceTimeBy(arrivalMs)
                analysis["A"] = usableAnalysis("A").copy(quality = TrackAnalysis.QUALITY_HEAD)
                preparer.onAnalysisUpdated("A")
                worker.submit {}.get(4, TimeUnit.SECONDS)
                assertEquals(maxWaitBoundaryMs - arrivalMs, preparer.clampedFullStructureWaitMs())
                if (arrivalMs == maxWaitBoundaryMs - 1_000L) {
                    scheduler.runCurrent()
                    scheduler.advanceTimeBy(999L)
                    worker.submit {}.get(4, TimeUnit.SECONDS)
                    assertNull(execution.currentState().plan)
                    scheduler.advanceTimeBy(1L)
                    scheduler.runCurrent()
                    worker.submit {}.get(4, TimeUnit.SECONDS)
                }
                assertEquals(PrepState.PREPARED, preparer.state.value?.state)
                val plan = requireNotNull(execution.currentState().plan)
                execution.dispatch(MixEvent.RendererPrepared(plan.planId, gen))
                scheduler.advanceTimeBy(8_000L)
                assertTrue(execution.dispatch(MixEvent.Tick(10_000L, true, elapsedMs = scheduler.currentTime)).first is MixState.Ready)
            } finally {
                preparer.release()
                execution.close()
                scope.cancel()
            }
        }
    }

    @Test
    fun fullAnalysisReplacesAReadyPlanOnlyWithEnoughLeadAndAConcreteReplacement() {
        for (scenario in listOf("upgrade", "near_exit", "refusal")) assertReadyUpgrade(scenario)
    }

    @Test
    fun shadowUpgradeFailurePreservesWorkingReadySession() {
        assertReadyUpgrade("renderer_failure")
    }

    @Test
    fun stemmedShadowUpgradeKeepsTheOldPairReadyUntilSeparationCompletes() {
        assertReadyUpgrade("stemmed_upgrade")
    }

    @Test
    fun rejectedShadowUpgradeRestoresWorkingReadySession() {
        assertReadyUpgrade("dispatch_refusal")
    }

    @Test
    fun lowMemoryRefusesShadowUpgradeAndKeepsTheReadyMix() {
        assertReadyUpgrade("low_memory")
    }

    @Test
    fun lateCacheStemsUpgradeOnlyTheExactFrozenWindowsAndKeepTheSafeSessionUntilAccepted() {
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val worker = Executors.newSingleThreadExecutor()
        val analyses = mapOf(
            "A" to usableAnalysis("A", bpm = 120.0, duration = 240.0),
            "B" to usableAnalysis("B", bpm = 120.0, duration = 240.0),
        )
        val selectors = AtomicInteger()
        val decodes = AtomicInteger()
        val cacheState = AtomicInteger()
        val upgradeResults = CopyOnWriteArrayList<Map<String, Any?>>()
        val adapter = PrepOnlyDeckAdapter()
        val execution = MixExecutor(adapter, callbackAdmission = { true })
        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { analyses.getValue(it) },
            analysisUpdates = MutableSharedFlow(),
            canUseStems = { false },
            capabilities = { ChoreoCaps.ALL },
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            positionSecProvider = { 10.0 },
            planSelector = TransitionPlanSelector { input ->
                selectors.incrementAndGet()
                val selected = selectedTestPlan(input, testPlan(), "C3")
                val plan = requireNotNull(selected.transitionPlanV1)
                selected.copy(transitionPlanV1 = plan.copy(requiredStems = plan.requiredStems +
                    DeckStemRequirement(DeckTarget.IN, CoreStemKind.DRUMS)))
            },
            decodeRegion = { track, from, to, rate ->
                decodes.incrementAndGet()
                decodedRegion(track, from, to, rate)
            },
            separateStems = { _, _, _, _, _, _ -> error("A cache arrival must not run inference") },
            cachedStemProvider = { id -> StemProvider { left, _, rate, start ->
                when {
                    id == "A" -> dummyStems(left.size, rate, start)
                    cacheState.get() == 0 -> null // Nothing on the required deck.
                    cacheState.get() == 1 -> dummyStems(left.size, rate, start, count = 2) // No drums.
                    cacheState.get() == 2 -> dummyStems(left.size, rate, start + 1.0 / rate) // Shifted by one sample.
                    else -> dummyStems(left.size, rate, start)
                }
            } },
            mainDispatcher = dispatcher,
            executor = worker,
            memorySufficientForShadowUpgrade = { true },
            fullStructureWaitMs = 0L,
            telemetryEvent = { name, fields -> if (name == "mix.upgrade.result") upgradeResults += fields },
        )
        var drySession: LoopMixSession? = null
        try {
            preparer.attachExecutionBridge(execution)
            val gen = execution.dispatch(MixEvent.NextKnown(PairKey("A", "B"), 10_000L, CoreDjLevel.CLUB)).first.generation
            preparer.trigger(PrepRequest(
                PrepTrack("A", 240.0), PrepTrack("B", 240.0), DjLevel.CLUB, 10.0,
                sampleRate = 8_000, machineGeneration = gen,
            ))
            worker.submit {}.get(4, TimeUnit.SECONDS)
            val prepared = requireNotNull(preparer.state.value)
            val plan = requireNotNull(prepared.transitionPlanV1)
            assertTrue(plan.requiredStems.any { it.deck == DeckTarget.OUT })
            assertTrue(plan.requiredStems.any { it.deck == DeckTarget.IN })
            val session = testPreparedLoopSession(
                requireNotNull(prepared.plan), prepared.outId, prepared.inId, prepared.sampleRate, gen, plan.planId,
            ).also { drySession = it }
            val field = PairPreparer::class.java.getDeclaredField("_state").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val state = field.get(preparer) as MutableStateFlow<PreparedPair?>
            val dryPair = prepared.withPreparedSession(session, useNoStemVariant = true)
            state.value = dryPair
            val dry = execution.dispatch(
                MixEvent.RendererPrepared(plan.planId, gen, usedNoStemVariant = true, tier = RendererTier.SAFE_TIER0),
            ).first as MixState.Ready
            assertFalse(dry.heroUpgradeOpen)
            val requestsBefore = adapter.rendererRequests.size
            val selectsBefore = selectors.get()
            val decodesBefore = decodes.get()

            repeat(3) { attempt ->
                cacheState.set(attempt)
                preparer.onStemCacheUpdated("B")
                worker.submit {}.get(4, TimeUnit.SECONDS)
                assertEquals("same_plan_stems_incomplete", upgradeResults.last()["reason"])
                assertSame(dryPair, state.value)
                assertEquals(dry, execution.currentState())
            }
            assertEquals(requestsBefore, adapter.rendererRequests.size)

            // A publisher that loses its CAS may not leave the reducer waiting on nonexistent inputs.
            assertFalse(execution.publishCachedHeroIfAccepted(MixEvent.StemsReady(plan.planId, gen,
                plan.requiredStems.size, plan.requiredStems.size, variantRevision = dry.variantRevision,
                cacheArrivalPositionMs = 10_000L)) { false })
            assertEquals(dry, execution.currentState())
            cacheState.set(3)
            preparer.onStemCacheUpdated("B")
            worker.submit {}.get(4, TimeUnit.SECONDS)

            assertEquals(
                "stems upgrade refused; ${shadowHeadroomReport()}",
                "hero_stems_staged", upgradeResults.last()["reason"],
            )
            val pending = execution.currentState() as MixState.Ready
            assertEquals(plan, pending.plan)
            assertTrue(pending.heroUpgradeOpen)
            assertTrue(pending.usingNoStemVariant)
            assertEquals(requestsBefore + 1, adapter.rendererRequests.size)
            assertEquals(selectsBefore, selectors.get())
            assertEquals(decodesBefore, decodes.get())
            val staged = requireNotNull(state.value)
            assertEquals(pending.variantRevision, staged.variantRevision)
            assertNotNull(staged.outStems)
            assertNotNull(staged.inStems)
            assertSame(dryPair.outRegion, staged.outRegion)
            assertSame(dryPair.inRegion, staged.inRegion)
            assertSame(dryPair.plan, staged.plan)
            assertSame(session, staged.preparedSession)
            assertTrue(staged.preparedSessionNoStem)

            val hero = MixEvent.RendererPrepared(plan.planId, gen, tier = RendererTier.HERO_TIER1,
                variantRevision = pending.variantRevision)
            val commit = plan.frozenExitMs - MixMachineConfig.DEFAULT.commitLeadMs(plan.barDurationMs)
            assertFalse(execution.publishHeroRendererIfAccepted(hero, commit) { error("late hero publication") })
            val armed = execution.dispatch(MixEvent.Tick(commit, isPlaying = true)).first as MixState.Armed
            assertTrue(armed.usingNoStemVariant)
            assertSame(session, preparer.consumePreparedSession("A", "B", gen, true, plan.planId))
        } finally {
            preparer.release()
            drySession?.close()
            execution.close()
            worker.shutdownNow()
            scope.cancel()
        }
    }

    /**
     * Measured shadow-upgrade memory gate state for failure messages: the default
     * check compares maxMemory against total-free (uncollected garbage counts as
     * used) and requires 64 MiB of headroom (MIN_SHADOW_JAVA_HEAP_HEADROOM_BYTES).
     */
    private fun shadowHeadroomReport(): String {
        val runtime = Runtime.getRuntime()
        val used = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        return "max=${runtime.maxMemory()} total=${runtime.totalMemory()} free=${runtime.freeMemory()} " +
            "used=$used headroom=${runtime.maxMemory() - used} required=67108864 " +
            "sufficient=${PairPreparer.defaultShadowMemorySufficient()}"
    }

    private fun assertReadyUpgrade(scenario: String) {
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val worker = Executors.newSingleThreadExecutor()
        val fullOut = usableAnalysis("A", bpm = 120.0, duration = 240.0)
        val analyses = ConcurrentHashMap(mapOf(
            "A" to fullOut.copy(quality = TrackAnalysis.QUALITY_HEAD),
            "B" to usableAnalysis("B", bpm = 120.0, duration = 240.0),
        ))
        val plannedQualities = CopyOnWriteArrayList<String>()
        val adapter = PrepOnlyDeckAdapter()
        val admitCallbacks = AtomicBoolean(true)
        val execution = MixExecutor(adapter, callbackAdmission = admitCallbacks::get)
        var oldSession: LoopMixSession? = null
        var shadowSession: LoopMixSession? = null
        var stateDuringShadowBuild: MixState? = null
        val lowMemory = scenario == "low_memory"
        val stemmedUpgrade = scenario == "stemmed_upgrade" || lowMemory
        val stemEntered = CountDownLatch(1)
        val releaseStems = CountDownLatch(1)
        val positionSec = if (scenario == "near_exit") 140.0 else 10.0
        val preparer = PairPreparer(
            freshStemPeakBytes = { 0L }, // fake separator: sub-budget model peak
            scope = scope,
            analysisFor = { analyses.getValue(it) },
            analysisUpdates = MutableSharedFlow(),
            canUseStems = { stemmedUpgrade },
            // Some window is cached, so stem moves may be generated; the exact windows are still computed here.
            cachedStemCoverage = { _, _, _, _, _ -> stemmedUpgrade },
            capabilities = { if (stemmedUpgrade) ChoreoCaps.ALL else 0 },
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            positionSecProvider = { positionSec },
            planSelector = TransitionPlanSelector { input ->
                val quality = input.outAnalysis.quality
                plannedQualities += quality
                when {
                    quality != TrackAnalysis.QUALITY_FULL -> selectedTestPlan(input, testPlan(), "S5")
                    scenario == "refusal" -> null
                    else -> selectedTestPlan(input, testPlan(outStart = 190.0), if (stemmedUpgrade) "C3" else "S3")
                }
            },
            decodeRegion = ::decodedRegion,
            separateStems = { _, left, _, rate, start, _ ->
                check(stemmedUpgrade)
                stemEntered.countDown()
                if (releaseStems.await(4, TimeUnit.SECONDS)) dummyStems(left.size, rate, start) else null
            },
            mainDispatcher = dispatcher,
            executor = worker,
            memorySufficientForShadowUpgrade = { !lowMemory },
            fullStructureWaitMs = 0L,
            customShadowSessionBuilder = { shadow, _ ->
                stateDuringShadowBuild = execution.currentState()
                if (scenario == "renderer_failure") null else {
                    val plan = requireNotNull(shadow.transitionPlanV1)
                    testPreparedLoopSession(
                        requireNotNull(shadow.plan), shadow.outId, shadow.inId, shadow.sampleRate,
                        shadow.generation, plan.planId,
                    ).also {
                        shadowSession = it
                        if (scenario == "dispatch_refusal") admitCallbacks.set(false)
                    }
                }
            },
        )
        try {
            preparer.attachExecutionBridge(execution)
            val pair = PairKey("A", "B")
            val positionMs = (positionSec * 1000).roundToLong()
            val gen = execution.dispatch(MixEvent.NextKnown(pair, positionMs, CoreDjLevel.CLUB)).first.generation
            preparer.trigger(PrepRequest(
                PrepTrack("A", 240.0), PrepTrack("B", 240.0), DjLevel.CLUB, positionSec,
                sampleRate = 8_000, machineGeneration = gen,
            ))
            worker.submit {}.get(4, TimeUnit.SECONDS)
            val prepared = requireNotNull(preparer.state.value)
            val old = requireNotNull(prepared.transitionPlanV1)
            assertEquals(PrepState.PREPARED, prepared.state)
            val session = testPreparedLoopSession(
                requireNotNull(prepared.plan), prepared.outId, prepared.inId, prepared.sampleRate, gen, old.planId,
            ).also { oldSession = it }
            val working = prepared.copy(preparedSession = session)
            val field = PairPreparer::class.java.getDeclaredField("_state").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (field.get(preparer) as MutableStateFlow<PreparedPair?>).value = working
            val ready = execution.dispatch(MixEvent.RendererPrepared(old.planId, gen)).first as MixState.Ready

            analyses["A"] = fullOut
            preparer.onAnalysisUpdated("A")
            if (stemmedUpgrade) {
                if (lowMemory) {
                    // Memory gate refused the shadow upgrade before separation:
                    // the separator is never entered and the ready mix is untouched.
                    assertEquals(1L, stemEntered.count)
                    assertSame(ready, execution.currentState())
                    assertSame(working, preparer.state.value)
                } else {
                    val entered = stemEntered.await(4, TimeUnit.SECONDS)
                    assertTrue("stem separation never entered; ${shadowHeadroomReport()}", entered)
                    assertSame(ready, execution.currentState())
                    assertSame(working, preparer.state.value)
                    releaseStems.countDown()
                }
            }
            worker.submit {}.get(4, TimeUnit.SECONDS)

            val snapshot = requireNotNull(preparer.state.value)
            assertEquals(PrepState.PREPARED, snapshot.state)
            if (scenario == "upgrade" || (stemmedUpgrade && !lowMemory)) {
                assertSame(ready, stateDuringShadowBuild)
                val updated = execution.currentState() as MixState.Ready
                val replacement = updated.plan
                assertEquals(if (stemmedUpgrade) "C3" else "S3", replacement.recipeId)
                assertEquals(190_000L, replacement.frozenExitMs)
                assertEquals(gen, updated.generation)
                assertEquals(TrackAnalysis.QUALITY_FULL, snapshot.outAnalysis?.quality)
                assertEquals(replacement, snapshot.transitionPlanV1)
                assertSame(shadowSession, snapshot.preparedSession)
                assertFalse(updated.usingNoStemVariant)
                assertFalse(session.claimPreparedOwnership())
                assertEquals(updated, execution.dispatch(MixEvent.RendererPrepared(old.planId, gen)).first)
            } else {
                assertSame(ready, execution.currentState())
                assertEquals(old, snapshot.transitionPlanV1)
                assertSame(session, snapshot.preparedSession)
                assertTrue(session.claimPreparedOwnership())
                if (scenario != "near_exit") assertSame(working, snapshot)
                if (scenario == "renderer_failure" || scenario == "dispatch_refusal") {
                    assertSame(ready, stateDuringShadowBuild)
                }
                if (scenario == "dispatch_refusal") {
                    assertFalse(requireNotNull(shadowSession).claimPreparedOwnership())
                }
            }
            assertEquals(listOf(old.planId), adapter.rendererRequests)
            assertEquals(0, adapter.cancellations)
            val expectedCalls = if (scenario == "near_exit" || lowMemory) listOf(TrackAnalysis.QUALITY_HEAD)
                else listOf(TrackAnalysis.QUALITY_HEAD, TrackAnalysis.QUALITY_FULL)
            assertEquals(scenario, expectedCalls, plannedQualities)
        } finally {
            releaseStems.countDown()
            preparer.release()
            oldSession?.close()
            shadowSession?.close()
            execution.close()
            scope.cancel()
        }
    }

    @Test
    fun machineReadyDiscardsLateRefinementAndFiresTheArmedPlan() {
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val worker = Executors.newSingleThreadExecutor()
        val refining = CountDownLatch(1)
        val finishRefining = CountDownLatch(1)
        val selections = AtomicInteger()
        val decodes = AtomicInteger()
        val discards = CopyOnWriteArrayList<Map<String, Any?>>()
        val analyses = ConcurrentHashMap(mapOf(
            "A" to usableAnalysis("A", bpm = 120.0, duration = 240.0),
            "B" to usableAnalysis("B", bpm = 120.0, duration = 240.0).copy(quality = TrackAnalysis.QUALITY_HEAD),
        ))
        val adapter = PrepOnlyDeckAdapter()
        val execution = MixExecutor(adapter)
        val preparer = PairPreparer(
            scope = scope, analysisFor = { analyses.getValue(it) }, analysisUpdates = MutableSharedFlow(),
            canUseStems = { false }, capabilities = { 0 }, songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            positionSecProvider = { 10.0 }, fullStructureWaitMs = 0L,
            planSelector = TransitionPlanSelector { input ->
                val call = selections.incrementAndGet()
                val selected = selectedTestPlan(input, testPlan(inStart = if (call == 1) 8.0 else 48.0),
                    if (call == 1) "S5" else "S3")
                if (call == 2) {
                    refining.countDown()
                    check(finishRefining.await(4, TimeUnit.SECONDS))
                }
                selected
            },
            decodeRegion = { track, from, to, rate -> decodes.incrementAndGet(); decodedRegion(track, from, to, rate) },
            separateStems = { _, _, _, _, _, _ -> error("Dry execution must not separate stems") },
            telemetryEvent = { name, fields -> if (name == "mix.plan.discarded") discards += fields },
            mainDispatcher = dispatcher, executor = worker,
        )
        var session: LoopMixSession? = null
        try {
            preparer.attachExecutionBridge(execution)
            val gen = execution.dispatch(MixEvent.NextKnown(PairKey("A", "B"), 10_000L, CoreDjLevel.CLUB)).first.generation
            preparer.trigger(PrepRequest(PrepTrack("A", 240.0), PrepTrack("B", 240.0), DjLevel.CLUB,
                10.0, 8_000, machineGeneration = gen))
            worker.submit {}.get(4, TimeUnit.SECONDS)
            val prepared = requireNotNull(preparer.state.value)
            val old = requireNotNull(prepared.transitionPlanV1)
            assertTrue(execution.currentState() is MixState.Preparing)
            session = testPreparedLoopSession(requireNotNull(prepared.plan), "A", "B", 8_000, gen, old.planId)
            val working = prepared.copy(preparedSession = session)
            val field = PairPreparer::class.java.getDeclaredField("_state").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (field.get(preparer) as MutableStateFlow<PreparedPair?>).value = working

            analyses["B"] = analyses.getValue("B").copy(quality = TrackAnalysis.QUALITY_FULL)
            preparer.onAnalysisUpdated("B")
            assertTrue("Refinement must start while the machine is still preparing", refining.await(4, TimeUnit.SECONDS))
            val ready = execution.dispatch(MixEvent.RendererPrepared(old.planId, gen)).first
            assertTrue(ready is MixState.Ready)
            finishRefining.countDown()
            worker.submit {}.get(4, TimeUnit.SECONDS)

            assertSame("Rejected refinement must not replace or close the ready performance", working, preparer.state.value)
            assertSame(ready, execution.currentState())
            assertEquals("Rejected work must stop before decode", 2, decodes.get())
            assertEquals(1, discards.size)
            val armed = execution.dispatch(MixEvent.Tick(old.frozenExitMs - 1_000L, true)).first as MixState.Armed
            val (running, effects) = execution.dispatch(MixEvent.Tick(old.frozenExitMs, true))
            assertEquals(old.planId, armed.plan.planId)
            assertEquals(armed.plan.planId, (running as MixState.Running).plan.planId)
            assertEquals(listOf(armed.plan.planId), effects.filterIsInstance<MixEffect.Start>().map { it.planId })
            assertNotNull(preparer.consumePreparedSession("A", "B", gen, expectedPlanId = armed.plan.planId))
        } finally {
            finishRefining.countDown()
            preparer.release()
            session?.close()
            execution.close()
            scope.cancel()
        }
    }

    @Test
    fun readyReplacementUsesTheEarlierExitAndKeepsReadinessUntilUpgradeIsReady() {
        val generation = 1L
        val pair = PairKey("A", "B")
        val old = TransitionPlanV1(
            planId = "head", generation = generation, outTrackId = pair.outTrackId, inTrackId = pair.inTrackId,
            djLevel = CoreDjLevel.CLUB, geometry = TransitionGeometry.BRIDGE,
            frozenExitMs = 172_000L, frozenEntryMs = 0L, swapDownbeatMs = 180_000L,
            overlapDurationMs = 16_000L, barDurationMs = 2_000L, recipeId = "S5", recipeName = "Simple fade",
        )
        val replacement = old.copy(planId = "full", frozenExitMs = 160_000L, swapDownbeatMs = 168_000L, barDurationMs = 2_500L)
        val deadline = 135_000L // 160 seconds minus four 2.5-second bars and the 15-second margin.
        val ready = MixState.Ready(
            pair, generation, CoreDjLevel.CLUB, old, lastPositionMs = deadline - 1,
            excludedRecipeIds = setOf("S2"), isPlaying = false, userPaused = true, focusPaused = true,
        )
        assertSame(ready, MixMachine.reduce(ready, MixEvent.AnalysisReady("A", AnalysisLevel.FULL, generation)).first)
        assertSame(ready, MixMachine.reduce(ready, MixEvent.PlanFrozen(replacement, generation)).first)
        val event = MixEvent.PlanUpgradeReady(old.planId, replacement, usedNoStemVariant = true)
        val tooClose = ready.copy(lastPositionMs = deadline)
        assertSame(tooClose, MixMachine.reduce(tooClose, event).first)
        assertSame(ready, MixMachine.reduce(ready, event.copy(previousPlanId = "stale")).first)
        assertSame(ready, MixMachine.reduce(ready, event.copy(generation = generation + 1)).first)
        assertSame(ready, MixMachine.reduce(ready, event.copy(plan = replacement.copy(generation = generation + 1))).first)
        assertSame(ready, MixMachine.reduce(ready, event.copy(plan = replacement.copy(inTrackId = "X"))).first)
        assertSame(ready, MixMachine.reduce(ready, event.copy(plan = old)).first)

        val (state, effects) = MixMachine.reduce(ready, event)
        val updated = state as MixState.Ready
        assertEquals(replacement, updated.plan)
        assertEquals(ready.excludedRecipeIds, updated.excludedRecipeIds)
        assertEquals(ready.lastPositionMs, updated.lastPositionMs)
        assertTrue(updated.userPaused && updated.focusPaused)
        assertTrue(updated.rendererPrepared && updated.usingNoStemVariant)
        assertFalse(updated.isPlaying)
        assertTrue(effects.none { it is MixEffect.CancelPrepare || it is MixEffect.PrepareRenderer })
    }

    private fun selectedTestPlan(input: PlanInput, plan: LoopMix.Plan, recipeId: String): SelectedPlan {
        val prep = ChoreoSessionGlue.Prep(
            plan, null, null, input.caps, input.djLevel,
            com.music.bitchord.playback.smart.choreo.StructureView.best(input.outSongMap, input.outAnalysis),
            com.music.bitchord.playback.smart.choreo.StructureView.best(input.inSongMap, input.inAnalysis),
            "${input.outTrack.id}->${input.inTrack.id}", false, "",
        )
        return selectedPlan(input, plan, prep, recipeId)
    }

    private class PrepOnlyDeckAdapter(
        val onStart: (MixEffect.StartPrepare) -> Unit = {},
        val onCancel: (Long) -> Unit = {},
    ) : MixDeckAdapter {
        val rendererRequests = CopyOnWriteArrayList<String>()
        var cancellations = 0

        override fun startPrepare(pair: PairKey, generation: Long, djLevel: CoreDjLevel, positionMs: Long, minExitMs: Long?, preferNoStemVariant: Boolean, excludedRecipeIds: Set<String>) {
            onStart(MixEffect.StartPrepare(pair, generation, djLevel, positionMs, minExitMs, preferNoStemVariant, excludedRecipeIds))
        }
        override fun cancelPrepare(generation: Long) { cancellations++; onCancel(generation) }
        override fun prepareRendererOffThread(planId: String, generation: Long, useNoStemVariant: Boolean) { rendererRequests += planId }
        override fun armTransition(planId: String, generation: Long, atMs: Long, btLatencyOffsetMs: Long) = Unit
        override fun disarmTransition(planId: String, generation: Long) = Unit
        override fun startTransition(planId: String, generation: Long) = Unit
        override fun pauseBothInSync(generation: Long, byUser: Boolean) = Unit
        override fun resumeBothInSync(generation: Long) = Unit
        override fun retireDeck(deck: DeckTarget, generation: Long, preserveSurvivor: Boolean) = Unit
        override fun completeHandover(planId: String, generation: Long) = Unit
    }

    @Test
    fun fullLifecycleTransitionsDedupSeekGenerationAndTelemetryWork() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val updates = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val analyses = ConcurrentHashMap<String, TrackAnalysis>()
        val stemLock = Any()
        val nowClock = AtomicLong(1_000L)
        val decodeCalls = AtomicInteger(0)
        val stemCalls = AtomicInteger(0)
        val threadNames = CopyOnWriteArrayList<String>()
        val artworkItems = CopyOnWriteArrayList<String>()
        val emittedTimings = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()
        val preparedLatch = AtomicReferenceLatch()

        val preparer = PairPreparer(
            freshStemPeakBytes = { 0L }, // fake separator: sub-budget model peak
            scope = scope,
            analysisFor = { analyses[it] ?: TrackAnalysis(trackId = it) },
            analysisUpdates = updates,
            analysisRunningFor = { id -> !analyses.containsKey(id) },
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            canUseStems = { true },
            // Some window is cached, so stem moves may be generated; the exact windows are still computed here.
            cachedStemCoverage = { _, _, _, _, _ -> true },
            planSelector = TransitionPlanSelector { input ->
                val plan = testPlan(outStart = if (input.positionSec > 165.0) 176.0 else 160.0)
                val prep = ChoreoSessionGlue.Prep(
                    plan = plan,
                    forced = null,
                    forcedRecipe = null,
                    caps = ChoreoCaps.ALL,
                    level = input.djLevel,
                    outStructure = com.music.bitchord.playback.smart.choreo.StructureView.best(input.outSongMap, input.outAnalysis),
                    inStructure = com.music.bitchord.playback.smart.choreo.StructureView.best(input.inSongMap, input.inAnalysis),
                    pairKey = "${input.outTrack.id}->${input.inTrack.id}",
                    albumOrder = false,
                    note = "",
                )
                selectedPlan(input, plan, prep, "C3")
            },
            decodeRegion = { track, from, to, rate ->
                threadNames += Thread.currentThread().name
                decodeCalls.incrementAndGet()
                decodedRegion(track, from, to, rate)
            },
            separateStems = { _, left, _, rate, start, _ ->
                threadNames += Thread.currentThread().name
                assertTrue("stemLock must be held during stem separation", Thread.holdsLock(stemLock))
                stemCalls.incrementAndGet()
                nowClock.addAndGet(50L)
                dummyStems(left.size, rate, start, count = 4)
            },
            stemLock = stemLock,
            onArtworkPrefetch = { item -> artworkItems += item.mediaId },
            capabilities = { ChoreoCaps.ALL },
            positionSecProvider = { 40.0 },
            nowMs = { nowClock.get() },
            mainDispatcher = dispatcher,
            telemetryEvent = { name, fields -> emittedTimings += name to fields },
            analysisWaitTimeoutMs = 5_000L,
            fullPreferredWaitMs = 0L,
        )

        val statesSeen = CopyOnWriteArrayList<PrepState>()
        scheduler.runCurrent()
        val collectJob = kotlinx.coroutines.runBlocking {
            // Observe background states briefly until PREPARED lands.
            val req = PrepRequest(
                outTrack = PrepTrack("A", 200.0, mediaItem = MediaItem.Builder().setMediaId("A").build()),
                inTrack = PrepTrack("B", 200.0, mediaItem = MediaItem.Builder().setMediaId("B").build()),
                djLevel = DjLevel.CLUB,
                positionSec = 10.0,
                sampleRate = 8_000,
            )
            preparer.trigger(req)
            // Deliver analyses via analysisUpdates so reactive wait wakes immediately.
            analyses["A"] = usableAnalysis("A", 120.0)
            analyses["B"] = usableAnalysis("B", 120.0)
            nowClock.addAndGet(25L)
            updates.emit("A")
            updates.emit("B")
            scheduler.advanceUntilIdle()

            val snap = preparedLatch.await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } }
            assertNotNull("PairPreparer must reach PREPARED", snap)
            val ready = snap!!
            assertEquals("djmix-prep", threadNames.firstOrNull())
            assertTrue("Prep/decode work must stay on djmix-prep, stems on djmix-stems", threadNames.all { it == "djmix-prep" || it == "djmix-stems" })
            assertTrue("SCNet stems must run on dedicated djmix-stems thread (AE3 Part A 3.2)", "djmix-stems" in threadNames)
            val consumed = emittedTimings.filter { it.first == "mix.stems.consumed" }.map { it.second }
            assertTrue("stem work is attributed to the plan that consumed it", consumed.any {
                it["planId"] == ready.transitionPlanV1?.planId && (it["out"] as? String)?.startsWith("A@") == true &&
                    (it["out"] as String).contains("origin=computed")
            })
            assertEquals(2, decodeCalls.get())
            assertTrue("Stems separated on CLUB", stemCalls.get() >= 1)
            assertNotNull(ready.outRegion)
            assertNotNull(ready.inRegion)
            assertEquals("C3", ready.frozenRecipe?.id)
            assertEquals("C3 requires four OUT and two IN stems", 6, ready.transitionPlanV1!!.requiredStems.size)
            assertFalse(ready.useNoStemVariant)
            assertTrue(ready.timings.preparedLeadSec >= 100.0)

            // Artwork prefetch fires on main dispatcher.
            scheduler.advanceUntilIdle()
            assertEquals(listOf("B"), artworkItems.toList())

            // Duplicate trigger with same pair, level, and valid window must deduplicate!
            val prevDecodes = decodeCalls.get()
            preparer.trigger(req.copy(positionSec = 50.0))
            Thread.sleep(50)
            assertEquals(prevDecodes, decodeCalls.get())

            // Seek past planned exit window MUST re-trigger & produce a new window!
            preparer.onSeek(req.copy(positionSec = 166.0))
            val retimed = preparedLatch.await {
                preparer.state.value?.takeIf { it.state == PrepState.PREPARED && it.generation > ready.generation }
            }
            assertNotNull("Seeking past planned window must re-prepare", retimed)
            assertEquals(176.0, retimed!!.plannedWindowStartSec, 0.01)

            // Lifecycle transitions BUILDING -> ARMED -> RUNNING -> DONE
            preparer.markBuilding("A", "B")
            assertEquals(PrepState.BUILDING, preparer.state.value?.state)
            preparer.markArmed("A", "B", armLeadMs = 3_200L)
            assertEquals(PrepState.ARMED, preparer.state.value?.state)
            preparer.recordTiming("A", "B", buildMs = 410L)
            preparer.recordSplice("A", "B", limiterLatencyFrames = 144L)
            preparer.markRunning("A", "B")
            preparer.recordSplice("A", "B", spliceLagFrames = 0, spliceCorrelation = 0.998)
            assertEquals(PrepState.RUNNING, preparer.state.value?.state)
            preparer.markDone("A", "B")
            assertEquals(PrepState.DONE, preparer.state.value?.state)
            val finalTimings = preparer.state.value!!.timings
            preparer.emitTiming(finalTimings)
            val timingEvents = emittedTimings.filter { it.first == "mix.timing" }
            assertEquals(1, timingEvents.size)
            val fields = timingEvents.single().second
            assertEquals(20, fields.size)
            assertEquals(410L, fields["buildMs"])
            assertEquals(3_200L, fields["armLeadMs"])
            assertEquals("CLUB", fields["level"])
            assertEquals("v2-native", fields["path"])
            assertEquals(144L, fields["limiterLatencyFrames"])
            assertEquals(0, fields["spliceLagFrames"])
            assertEquals(0.998, fields["spliceCorrelation"])
        }
        @Suppress("UNUSED_VARIABLE") val unused = statesSeen to collectJob
        preparer.release()
        scope.cancel()
    }

    @Test
    fun machineGenerationSurvivesInvalidateAndRejectsStaleAdmission() {
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val preparer = generationIsolationPreparer(scope, dispatcher)
        val request = PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.SUBTLE, 10.0, 8_000)
        try {
            preparer.trigger(request.copy(machineGeneration = 1L))
            preparer.invalidate("cancelled:1")
            preparer.trigger(request.copy(machineGeneration = 2L))

            val ready = AtomicReferenceLatch().await {
                preparer.state.value?.takeIf { it.state == PrepState.PREPARED }
            }
            assertNotNull(ready)
            assertEquals(2L, ready!!.generation)

            // A stale machine event must not rewind or replace the newer prepared pair.
            preparer.trigger(request.copy(machineGeneration = 1L))
            assertEquals(PrepState.PREPARED, preparer.state.value?.state)
            assertEquals(2L, preparer.state.value?.generation)
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun standaloneTriggerCannotPreemptMachineOrPoisonNextMachineGeneration() {
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val preparer = generationIsolationPreparer(scope, dispatcher)
        val request = PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.SUBTLE, 10.0, 8_000)
        try {
            preparer.trigger(request.copy(machineGeneration = 1L))
            assertEquals(1L, preparer.state.value?.generation)

            // A renderer callback without a machine generation must not preempt live machine prep.
            preparer.trigger(request)
            assertEquals(1L, preparer.state.value?.generation)

            preparer.invalidate("cancelled:1")
            preparer.trigger(request)
            val standaloneGeneration = requireNotNull(preparer.state.value).generation
            assertTrue(standaloneGeneration >= (1L shl 50))

            preparer.trigger(request.copy(machineGeneration = 2L))
            val ready = AtomicReferenceLatch().await {
                preparer.state.value?.takeIf { it.state == PrepState.PREPARED }
            }
            assertNotNull(ready)
            assertEquals(2L, ready!!.generation)
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun generationBumpCancelsObsoleteStemRunBeforeStaleOverwrite() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val updates = MutableSharedFlow<String>(extraBufferCapacity = 8)
        val analyses = mapOf(
            "A" to usableAnalysis("A"),
            "B" to usableAnalysis("B"),
            "C" to usableAnalysis("C"),
        )
        val stemEntered = CountDownLatch(1)
        val abortedFirstRun = AtomicBoolean(false)
        val staleRunAborted = CountDownLatch(1)

        val preparer = PairPreparer(
            freshStemPeakBytes = { 0L }, // fake separator: sub-budget model peak
            memorySufficientForShadowUpgrade = { true },
            scope = scope,
            analysisFor = { analyses[it] ?: TrackAnalysis(trackId = it) },
            analysisUpdates = updates,
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            // Some window is cached, so stem moves may be generated; the exact windows are still computed here.
            cachedStemCoverage = { _, _, _, _, _ -> true },
            planSelector = TransitionPlanSelector { input ->
                val plan = testPlan()
                val prep = ChoreoSessionGlue.Prep(
                    plan, null, null, ChoreoCaps.ALL,
                    input.djLevel,
                    com.music.bitchord.playback.smart.choreo.StructureView.best(input.outSongMap, input.outAnalysis),
                    com.music.bitchord.playback.smart.choreo.StructureView.best(input.inSongMap, input.inAnalysis),
                    "${input.outTrack.id}->${input.inTrack.id}", false, "",
                )
                selectedPlan(input, plan, prep, "C3")
            },
            decodeRegion = ::decodedRegion,
            separateStems = { trackId, left, _, rate, start, shouldAbort ->
                if (trackId == "A" && stemEntered.count > 0L) {
                    stemEntered.countDown()
                    val deadline = System.currentTimeMillis() + 3_000L
                    while (!shouldAbort() && System.currentTimeMillis() < deadline) {
                        Thread.sleep(10)
                    }
                    if (shouldAbort()) {
                        abortedFirstRun.set(true)
                        staleRunAborted.countDown()
                        return@PairPreparer null
                    }
                }
                dummyStems(left.size, rate, start, count = 4)
            },
            capabilities = { ChoreoCaps.ALL },
            analysisWaitTimeoutMs = 2_000L,
            fullPreferredWaitMs = 0L,
        )

        preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB, 10.0, 8_000))
        assertTrue("First stemming run must start", stemEntered.await(3, TimeUnit.SECONDS))

        // Retarget to A -> C: bumps generation and must cleanly abort A -> B between chunks!
        preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("C", 200.0), DjLevel.CLUB, 10.0, 8_000))
        val ready = AtomicReferenceLatch().await {
            preparer.state.value?.takeIf { it.inId == "C" && it.state == PrepState.PREPARED }
        }
        assertNotNull(ready)
        // Dry-first READY may arrive before the canceled separation reaches its next chunk.
        assertTrue("Stale stem run must observe shouldAbort()=true", staleRunAborted.await(3, TimeUnit.SECONDS))
        assertTrue(abortedFirstRun.get())
        assertEquals("C", preparer.state.value?.inId)

        preparer.release()
        scope.cancel()
    }

    @Test
    fun stemUnavailableFallsBackToNoStemStepsAndChoreoSessionGlueNeverRunsSeparation() {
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
                val plan = testPlan()
                val prep = ChoreoSessionGlue.Prep(
                    plan, null, null, ChoreoCaps.ALL and ChoreoCaps.STEMS.inv(), input.djLevel,
                    com.music.bitchord.playback.smart.choreo.StructureView.best(input.outSongMap, input.outAnalysis),
                    com.music.bitchord.playback.smart.choreo.StructureView.best(input.inSongMap, input.inAnalysis),
                    "A->B", false, "",
                )
                selectedPlan(input, plan, prep, "S2")
            },
            decodeRegion = ::decodedRegion,
            separateStems = { _, _, _, _, _, _ ->
                stemCalls.incrementAndGet()
                null
            },
            capabilities = { ChoreoCaps.ALL and ChoreoCaps.STEMS.inv() },
            fullPreferredWaitMs = 0L,
        )

        preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.SUBTLE, 20.0, 8_000))
        val snap = AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } }
        assertNotNull(snap)
        assertEquals(0, stemCalls.get())
        assertNull(snap!!.outStems)
        assertNull(snap.inStems)
        assertEquals("S2", snap.frozenRecipe?.id)
        assertTrue(snap.frozenRecipe!!.noStemSteps.isNotEmpty())
        assertTrue(snap.useNoStemVariant)
        assertEquals(0, snap.timings.stems)

        // Direct ChoreoSessionGlue.choreograph accepts preparedScript with zero ONNX inference.
        val clock = LoopMix.Clock(snap.plan!!)
        val glueResult = ChoreoSessionGlue.choreograph(
            prep = snap.v2Prep!!,
            plan = snap.plan!!,
            clock = clock,
            sampleRate = 8_000,
            outRegion = snap.outRegion!!,
            inRegion = snap.inRegion!!,
            outAnalysis = analyses["A"],
            inAnalysis = analyses["B"],
            sungOut = null,
            sungIn = null,
            preparedOutStems = snap.outStems,
            preparedInStems = snap.inStems,
            preparedScript = snap.script,
        )
        assertNotNull(glueResult)
        assertFalse(glueResult!!.script.outUsesStems)

        preparer.release()
        scope.cancel()
    }

    @Test
    fun paddedWindowRespectsMaxStemRegionCapAndIndependentStemVsVocalLocks() {
        val (from, to) = PairPreparer.paddedWindow(
            coreFrom = 100.0, coreTo = 120.0, padSec = 6.0, trackDurationSec = 200.0, maxRegionSec = 40.0,
        )
        assertEquals(94.0, from, 1e-6)
        assertEquals(126.0, to, 1e-6)

        val (cappedFrom, cappedTo) = PairPreparer.paddedWindow(
            coreFrom = 100.0, coreTo = 136.0, padSec = 8.0, trackDurationSec = 200.0,
            maxRegionSec = AutomixV2Choreo.MAX_STEM_REGION_SEC,
        )
        assertTrue(cappedFrom <= 100.0 && cappedTo >= 136.0)
        assertEquals(40.0, cappedTo - cappedFrom, 1e-6)

        // Verify StemSeparator honors split locks (stemLock vs legacyLock/vocalLock) and shouldAbort.
        val savedEnabled = AutomixV2Stems.enabled
        val savedFourStem = AutomixV2Stems.fourStemEnabled
        val savedLegacy = AutomixV2Stems.legacyFallbackEnabled
        val tempDir: File = Files.createTempDirectory("stem-locks-").toFile()
        try {
            AutomixV2Stems.enabled = true
            AutomixV2Stems.fourStemEnabled = true
            AutomixV2Stems.legacyFallbackEnabled = true
            val stemLock = Any()
            val vocalLock = Any()
            val engineCalledOnBackground = AtomicBoolean(false)
            val fakeEngine = object : StemEngine {
                override val tag: String = "test4"
                override val modelRate: Int = 8_000
                override val baseConfidence: Float = 0.9f
                override fun separate(left: FloatArray, right: FloatArray, shouldStop: () -> Boolean): RawStems? {
                    if (shouldStop()) return null
                    engineCalledOnBackground.set(true)
                    assertTrue("4-stem must lock stemLock", Thread.holdsLock(stemLock))
                    assertFalse("4-stem must NOT lock vocalLock", Thread.holdsLock(vocalLock))
                    return RawStems(
                        arrayOf(FloatArray(left.size), FloatArray(left.size), FloatArray(left.size), FloatArray(left.size)),
                        arrayOf(FloatArray(left.size), FloatArray(left.size), FloatArray(left.size), FloatArray(left.size)),
                        0.01,
                    )
                }
                override fun release() {}
            }
            val legacyCalled = AtomicBoolean(false)
            val separator = StemSeparator(
                engine = { fakeEngine },
                legacy = LegacyTwoStem { l, r, _ ->
                    legacyCalled.set(true)
                    assertTrue("2-stem legacy must lock vocalLock", Thread.holdsLock(vocalLock))
                    assertFalse("2-stem legacy must NOT lock stemLock", Thread.holdsLock(stemLock))
                    (l.copyOf() to r.copyOf()) to (FloatArray(l.size) to FloatArray(r.size))
                },
                cache = StemCache({ tempDir }),
                resample = { s, _, _ -> s },
                modelLock = stemLock,
                legacyLock = vocalLock,
            )
            // shouldAbort=true aborts before engine runs.
            val aborted = separator.separateFor("t1", FloatArray(800), FloatArray(800), 8_000, 0.0) { true }
            assertNull(aborted)
            assertFalse(engineCalledOnBackground.get())

            // Holding vocalLock on ANOTHER thread while 4-stem runs does NOT deadlock/block 4-stem!
            val vocalLocked = CountDownLatch(1)
            val releaseVocal = CountDownLatch(1)
            val holder = Thread {
                synchronized(vocalLock) {
                    vocalLocked.countDown()
                    releaseVocal.await(4, TimeUnit.SECONDS)
                }
            }
            holder.start()
            assertTrue(vocalLocked.await(2, TimeUnit.SECONDS))
            val result = try {
                separator.separateFor("t1", FloatArray(800), FloatArray(800), 8_000, 0.0)
            } finally {
                releaseVocal.countDown()
                holder.join(2_000)
            }
            assertNotNull(result)
            assertTrue(engineCalledOnBackground.get())
            assertEquals(4, result!!.stemCount)

            // Holding stemLock on another thread while 2-stem legacy runs does NOT block legacy either.
            val legacySeparator = StemSeparator(
                engine = { null },
                legacy = LegacyTwoStem { l, r, _ ->
                    legacyCalled.set(true)
                    assertTrue("2-stem legacy must lock vocalLock", Thread.holdsLock(vocalLock))
                    assertFalse("2-stem legacy must NOT lock stemLock", Thread.holdsLock(stemLock))
                    (l.copyOf() to r.copyOf()) to (FloatArray(l.size) to FloatArray(r.size))
                },
                cache = StemCache({ tempDir }),
                resample = { s, _, _ -> s },
                modelLock = stemLock,
                legacyLock = vocalLock,
            )
            val stemLocked = CountDownLatch(1)
            val releaseStem = CountDownLatch(1)
            val stemHolder = Thread {
                synchronized(stemLock) {
                    stemLocked.countDown()
                    releaseStem.await(4, TimeUnit.SECONDS)
                }
            }
            stemHolder.start()
            assertTrue(stemLocked.await(2, TimeUnit.SECONDS))
            val legacyResult = try {
                legacySeparator.separateFor("t2", FloatArray(800), FloatArray(800), 8_000, 0.0)
            } finally {
                releaseStem.countDown()
                stemHolder.join(2_000)
            }
            assertNotNull(legacyResult)
            assertTrue(legacyCalled.get())
            assertEquals(2, legacyResult!!.stemCount)
        } finally {
            AutomixV2Stems.enabled = savedEnabled
            AutomixV2Stems.fourStemEnabled = savedFourStem
            AutomixV2Stems.legacyFallbackEnabled = savedLegacy
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun requiredStemsGatingSkipsUnneededDecksAndSeparatesOnlyOverlapWindow() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val analyses = ConcurrentHashMap(
            mapOf("A" to usableAnalysis("A", 120.0), "B" to usableAnalysis("B", 120.0)),
        )
        val separatedCalls = CopyOnWriteArrayList<Triple<String, Int, Double>>()
        val decodedSizes = ConcurrentHashMap<String, Int>()

        val preparer = PairPreparer(
            freshStemPeakBytes = { 0L }, // fake separator: sub-budget model peak
            scope = scope,
            analysisFor = { analyses.getValue(it) },
            analysisUpdates = MutableSharedFlow(),
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            canUseStems = { true },
            // Some window is cached, so stem moves may be generated; the exact windows are still computed here.
            cachedStemCoverage = { _, _, _, _, _ -> true },
            planSelector = TransitionPlanSelector { input ->
                val plan = LoopMix.Plan(
                    out = LoopMix.Pick(160.0, 168.0, 4, 0.5, 120.0, 0.0, LoopMix.Check.MASK),
                    inn = LoopMix.Pick(8.0, 16.0, 4, 0.5, 120.0, 0.0, LoopMix.Check.MASK),
                    fold = 1.0,
                    enterBars = 4,
                    rampBars = 8,
                    exitBars = 4,
                    totalBars = 16,
                )
                val prep = ChoreoSessionGlue.Prep(
                    plan = plan,
                    forced = null,
                    forcedRecipe = com.music.bitchord.playback.smart.choreo.RecipeId.F1,
                    caps = ChoreoCaps.ALL,
                    level = input.djLevel,
                    outStructure = com.music.bitchord.playback.smart.choreo.StructureView.best(input.outSongMap, input.outAnalysis),
                    inStructure = com.music.bitchord.playback.smart.choreo.StructureView.best(input.inSongMap, input.inAnalysis),
                    pairKey = "A->B",
                    albumOrder = false,
                    note = "",
                )
                selectedPlan(input, plan, prep, "F1")
            },
            decodeRegion = { track, from, to, rate ->
                decodedRegion(track, from, to, rate).also { decodedSizes[track.id] = it.left.size }
            },
            separateStems = { trackId, left, _, rate, start, _ ->
                separatedCalls += Triple(trackId, left.size, start)
                dummyStems(left.size, rate, start, count = 4)
            },
            capabilities = { ChoreoCaps.ALL },
            fullPreferredWaitMs = 0L,
        )

        preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.FESTIVAL, 10.0, 8_000))
        val snap = AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } }
        assertNotNull(snap)
        val outCalls = separatedCalls.filter { it.first == "A" }
        val inCalls = separatedCalls.filter { it.first == "B" }
        assertEquals("F1 has no OUT requirements and must skip OUT separation", 0, outCalls.size)
        assertEquals("F1 requires only IN stems", 1, inCalls.size)
        val decodedInFrames = decodedSizes.getValue("B")
        assertTrue(
            "SCNet must separate only overlap ± 1 bar (${inCalls.single().second}), strictly smaller than decoded region ($decodedInFrames)",
            inCalls.single().second < decodedInFrames,
        )
        assertNull(snap!!.outStems)
        assertNotNull(snap.inStems)
        assertFalse(snap.useNoStemVariant)
        assertTrue(
            "Composited inStems must remain aligned to inRegion",
            StemAdapter.matchesRegion(snap.inStems, snap.inRegion!!.left.size, 8_000),
        )

        preparer.release()
        scope.cancel()
    }

    @Test
    fun emptyRequiredStemsSkipsAllStemSeparationEvenOnClub() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val analyses = ConcurrentHashMap(
            mapOf("A" to usableAnalysis("A", 120.0), "B" to usableAnalysis("B", 120.0)),
        )
        val stemCalls = AtomicInteger(0)

        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { analyses.getValue(it) },
            analysisUpdates = MutableSharedFlow(),
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            canUseStems = { true },
            // Some window is cached, so stem moves may be generated; the exact windows are still computed here.
            cachedStemCoverage = { _, _, _, _, _ -> true },
            planSelector = TransitionPlanSelector { input ->
                val plan = testPlan()
                val prep = ChoreoSessionGlue.Prep(
                    plan = plan,
                    forced = null,
                    forcedRecipe = com.music.bitchord.playback.smart.choreo.RecipeId.C2,
                    caps = ChoreoCaps.ALL,
                    level = input.djLevel,
                    outStructure = com.music.bitchord.playback.smart.choreo.StructureView.best(input.outSongMap, input.outAnalysis),
                    inStructure = com.music.bitchord.playback.smart.choreo.StructureView.best(input.inSongMap, input.inAnalysis),
                    pairKey = "A->B",
                    albumOrder = false,
                    note = "",
                )
                selectedPlan(input, plan, prep, "C2")
            },
            decodeRegion = ::decodedRegion,
            separateStems = { _, _, _, _, _, _ ->
                stemCalls.incrementAndGet()
                null
            },
            capabilities = { ChoreoCaps.ALL },
            fullPreferredWaitMs = 0L,
        )

        preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB, 10.0, 8_000))
        val snap = AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } }
        assertNotNull(snap)
        assertEquals(0, stemCalls.get())
        assertNull(snap!!.outStems)
        assertNull(snap.inStems)

        preparer.release()
        scope.cancel()
    }

    @Test
    fun fullAnalysisUpgradeNeverDowngradesStemReadyPairToDry() {
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val worker = Executors.newSingleThreadExecutor()
        val fullOut = usableAnalysis("A", bpm = 120.0, duration = 240.0)
        val analyses = ConcurrentHashMap(mapOf(
            "A" to fullOut.copy(quality = TrackAnalysis.QUALITY_HEAD),
            "B" to usableAnalysis("B", bpm = 120.0, duration = 240.0),
        ))
        val adapter = PrepOnlyDeckAdapter()
        val execution = MixExecutor(adapter)
        var oldSession: LoopMixSession? = null
        var shadowSession: LoopMixSession? = null
        val preparer = PairPreparer(
            freshStemPeakBytes = { 0L }, // fake separator: sub-budget model peak
            scope = scope,
            analysisFor = { analyses.getValue(it) },
            analysisUpdates = MutableSharedFlow(),
            canUseStems = { true },
            // Some window is cached, so stem moves may be generated; the exact windows are still computed here.
            cachedStemCoverage = { _, _, _, _, _ -> true },
            capabilities = { ChoreoCaps.ALL },
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            positionSecProvider = { 10.0 },
            planSelector = TransitionPlanSelector { input ->
                if (input.outAnalysis.quality != TrackAnalysis.QUALITY_FULL) {
                    selectedTestPlan(input, testPlan(), "C3")
                } else {
                    selectedTestPlan(input, testPlan(outStart = 190.0), "S3")
                }
            },
            decodeRegion = ::decodedRegion,
            separateStems = { _, left, _, rate, start, _ -> dummyStems(left.size, rate, start, count = 4) },
            mainDispatcher = dispatcher,
            executor = worker,
            fullStructureWaitMs = 0L,
            customShadowSessionBuilder = { shadow, _ ->
                val plan = requireNotNull(shadow.transitionPlanV1)
                testPreparedLoopSession(
                    requireNotNull(shadow.plan), shadow.outId, shadow.inId, shadow.sampleRate,
                    shadow.generation, plan.planId,
                ).also { shadowSession = it }
            },
        )
        try {
            preparer.attachExecutionBridge(execution)
            val pair = PairKey("A", "B")
            val gen = execution.dispatch(MixEvent.NextKnown(pair, 10_000L, CoreDjLevel.CLUB)).first.generation
            preparer.trigger(PrepRequest(
                PrepTrack("A", 240.0), PrepTrack("B", 240.0), DjLevel.CLUB, 10.0,
                sampleRate = 8_000, machineGeneration = gen,
            ))
            val prepared = AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } }
            assertNotNull(prepared)
            worker.submit {}.get(4, TimeUnit.SECONDS)
            val old = requireNotNull(prepared!!.transitionPlanV1)
            assertNotNull(prepared.outStems)
            // PREPARED is published before StemsReady is reduced on the executor; wait for the real gate.
            assertNotNull(
                AtomicReferenceLatch().await {
                    when (val machine = execution.currentState()) {
                        is MixState.Preparing if machine.generation == gen &&
                            machine.plan?.planId == old.planId &&
                            machine.regionsReady &&
                            machine.stemsReady -> machine
                        else -> null
                    }
                },
            )
            val session = testPreparedLoopSession(
                requireNotNull(prepared.plan), prepared.outId, prepared.inId, prepared.sampleRate, gen, old.planId,
            ).also { oldSession = it }
            val working = prepared.copy(preparedSession = session)
            val field = PairPreparer::class.java.getDeclaredField("_state").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (field.get(preparer) as MutableStateFlow<PreparedPair?>).value = working
            execution.dispatch(MixEvent.RendererPrepared(old.planId, gen))
            val ready = requireNotNull(
                AtomicReferenceLatch().await { execution.currentState() as? MixState.Ready },
            ) { "RendererPrepared never reached Ready; machine=${execution.currentState()}" }

            analyses["A"] = fullOut
            preparer.onAnalysisUpdated("A")
            worker.submit {}.get(4, TimeUnit.SECONDS)

            val snapshot = requireNotNull(preparer.state.value)
            assertSame(ready, execution.currentState())
            assertEquals(old, snapshot.transitionPlanV1)
            assertFalse(snapshot.useNoStemVariant)
            assertNotNull(snapshot.outStems)
            assertSame(session, snapshot.preparedSession)
            assertTrue(session.claimPreparedOwnership())
        } finally {
            preparer.release()
            oldSession?.close()
            shadowSession?.close()
            execution.close()
            worker.shutdownNow()
            scope.cancel()
        }
    }

    @Test
    fun partialStemSurvivalPreservesOutVocalsAndOtherWhenInSeparationFails() {
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val worker = Executors.newSingleThreadExecutor()
        val analyses = mapOf(
            "A" to usableAnalysis("A", bpm = 120.0, duration = 200.0),
            "B" to usableAnalysis("B", bpm = 120.0, duration = 200.0),
        )
        val adapter = PrepOnlyDeckAdapter()
        val execution = MixExecutor(adapter)
        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { analyses.getValue(it) },
            analysisUpdates = MutableSharedFlow(),
            canUseStems = { true },
            // A's two-stem split is in the queue cache (what C4 needs); B has nothing. A stem move never waits on
            // live separation, so the cache is where its vocal split comes from.
            cachedStemCoverage = { id, _, _, _, _ -> id == "A" },
            cachedStemProvider = { id -> com.music.bitchord.playback.smart.StemProvider { l, _, rate, start ->
                if (id == "A") dummyStems(l.size, rate, start, count = 2) else null
            } },
            capabilities = { ChoreoCaps.ALL },
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            planSelector = TransitionPlanSelector { input ->
                val selected = selectedTestPlan(input, testPlan(), "C4")
                selected.copy(transitionPlanV1 = requireNotNull(selected.transitionPlanV1).copy(
                    recipeParams = mapOf("clubEngine" to 1.0),
                    // C4's own requirement: A's vocal split and its residual, nothing from B.
                    requiredStems = setOf(
                        com.music.bitchord.djmix.core.contracts.DeckStemRequirement(DeckTarget.OUT, com.music.bitchord.djmix.core.contracts.StemKind.VOCALS),
                        com.music.bitchord.djmix.core.contracts.DeckStemRequirement(DeckTarget.OUT, com.music.bitchord.djmix.core.contracts.StemKind.OTHER)),
                    choreography = com.music.bitchord.djmix.core.contracts.Vc108Choreography(
                        com.music.bitchord.djmix.core.contracts.DjTechnique.ACAPELLA_RIDE, beatMatched = true),
                ))
            },
            decodeRegion = ::decodedRegion,
            separateStems = { _, _, _, _, _, _ -> error("a stem move never waits on live separation") },
            mainDispatcher = dispatcher,
            executor = worker,
            fullPreferredWaitMs = 0L,
        )
        try {
            preparer.attachExecutionBridge(execution)
            val gen = execution.dispatch(MixEvent.NextKnown(PairKey("A", "B"), 10_000L, CoreDjLevel.CLUB)).first.generation
            preparer.trigger(PrepRequest(
                PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB, 10.0,
                sampleRate = 8_000, machineGeneration = gen,
            ))
            val snap = AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } }
            assertNotNull(snap)
            assertNotNull(snap!!.outStems)
            assertNull(snap.inStems)
            assertFalse("C4 with OUT VOCALS+OTHER must stay stem-enabled", snap.useNoStemVariant)
            assertEquals(2, snap.timings.stems)

            assertNotNull(AtomicReferenceLatch().await { if (adapter.rendererRequests.isNotEmpty()) true else null })
            val preparing = execution.currentState() as MixState.Preparing
            assertTrue(preparing.stemsReady)
            assertFalse(preparing.usingNoStemVariant)
            assertEquals(listOf(snap.transitionPlanV1!!.planId), adapter.rendererRequests)
        } finally {
            preparer.release()
            execution.close()
            worker.shutdownNow()
            scope.cancel()
        }
    }

    @Test
    fun slowTempoOverlapWindowsUsePaddedWindowAndDoNotSkipSeparation() {
        val sampleRate = 8_000
        val outA = usableAnalysis("A", bpm = 75.0, duration = 240.0)
        val inA = usableAnalysis("B", bpm = 75.0, duration = 240.0)
        val plan = LoopMix.Plan(
            out = LoopMix.Pick(140.0, 149.6, 3, 0.8, 75.0, 0.0, LoopMix.Check.MASK),
            inn = LoopMix.Pick(8.0, 17.6, 3, 0.8, 75.0, 0.0, LoopMix.Check.MASK),
            fold = 1.0,
            enterBars = 4,
            rampBars = 8,
            exitBars = 4,
            totalBars = 16,
            outLoops = false,
            inLoops = false,
        )
        val longFrames = 65 * sampleRate
        val outReg = LoopRegion(FloatArray(longFrames), FloatArray(longFrames), 130.0)
        val inReg = LoopRegion(FloatArray(longFrames), FloatArray(longFrames), 0.0)
        val (outBounds, inBounds) = StemWindowPlanner.computeStemOverlapWindows(
            effectivePlan = plan,
            outRegion = outReg,
            inRegion = inReg,
            outA = outA,
            inA = inA,
            sampleRate = sampleRate,
            straightRateMode = null,
            level = DjLevel.CLUB,
            windowStartSec = 140.0,
            windowEndSec = 191.2,
            entryCueSec = 8.0,
        )
        assertNotNull(outBounds)
        assertNotNull(inBounds)
        assertTrue(outBounds!!.first >= outReg.start)
        assertTrue(inBounds!!.first >= inReg.start)

        // Even with >40s core overlap (51.2s at 75 BPM 16 bars), PairPreparer must still invoke separateStems.
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val separatedIds = CopyOnWriteArrayList<String>()
        val preparer = PairPreparer(
            freshStemPeakBytes = { 0L }, // fake separator: sub-budget model peak
            scope = scope,
            analysisFor = { if (it == "A") outA else inA },
            analysisUpdates = MutableSharedFlow(),
            canUseStems = { true },
            // Some window is cached, so stem moves may be generated; the exact windows are still computed here.
            cachedStemCoverage = { _, _, _, _, _ -> true },
            capabilities = { ChoreoCaps.ALL },
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            planSelector = TransitionPlanSelector { input -> selectedTestPlan(input, plan, "C3") },
            decodeRegion = ::decodedRegion,
            separateStems = { trackId, left, _, rate, start, _ ->
                separatedIds += trackId
                dummyStems(left.size, rate, start, count = 4)
            },
            mainDispatcher = dispatcher,
            fullPreferredWaitMs = 0L,
        )
        try {
            preparer.trigger(PrepRequest(PrepTrack("A", 240.0), PrepTrack("B", 240.0), DjLevel.CLUB, 10.0, sampleRate))
            val snap = AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } }
            assertNotNull(snap)
            assertTrue("Slow-tempo >40s overlap must still run separation", "A" in separatedIds)
            assertNotNull(snap!!.outStems)
        } finally {
            preparer.release()
            scope.cancel()
        }
    }

    @Test
    fun separateBoundedDoesNotExpireWhileWaitingOnHeavyLock() {
        val dispatcher = StandardTestDispatcher(TestCoroutineScheduler())
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val analyses = mapOf(
            "A" to usableAnalysis("A", bpm = 120.0, duration = 200.0),
            "B" to usableAnalysis("B", bpm = 120.0, duration = 200.0),
        )
        val lockAcquired = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val holder = Thread {
            DjmixHeavyJobLock.withHeavyJobLock {
                lockAcquired.countDown()
                releaseLock.await(4, TimeUnit.SECONDS)
            }
        }
        holder.start()
        assertTrue(lockAcquired.await(2, TimeUnit.SECONDS))
        val preparer = PairPreparer(
            freshStemPeakBytes = { 0L }, // fake separator: sub-budget model peak
            scope = scope,
            analysisFor = { analyses.getValue(it) },
            analysisUpdates = MutableSharedFlow(),
            canUseStems = { true },
            // Some window is cached, so stem moves may be generated; the exact windows are still computed here.
            cachedStemCoverage = { _, _, _, _, _ -> true },
            capabilities = { ChoreoCaps.ALL },
            songMapFor = { id, a -> SongMaps.fromAnalysis(id, a) },
            planSelector = TransitionPlanSelector { input -> selectedTestPlan(input, testPlan(), "C3") },
            decodeRegion = ::decodedRegion,
            separateStems = { _, left, _, rate, start, shouldAbort ->
                if (shouldAbort()) null else dummyStems(left.size, rate, start, count = 4)
            },
            mainDispatcher = dispatcher,
            fullPreferredWaitMs = 0L,
        )
        try {
            preparer.trigger(PrepRequest(PrepTrack("A", 200.0), PrepTrack("B", 200.0), DjLevel.CLUB, 10.0, 8_000))
            Thread.sleep(150)
            releaseLock.countDown()
            holder.join(2_000)
            val snap = AtomicReferenceLatch().await { preparer.state.value?.takeIf { it.state == PrepState.PREPARED } }
            assertNotNull(snap)
            assertNotNull(snap!!.outStems)
            assertFalse(snap.useNoStemVariant)
        } finally {
            releaseLock.countDown()
            holder.join(2_000)
            preparer.release()
            scope.cancel()
        }
    }

    private fun generationIsolationPreparer(scope: CoroutineScope, dispatcher: CoroutineDispatcher): PairPreparer {
        val analyses = mapOf("A" to usableAnalysis("A"), "B" to usableAnalysis("B"))
        return PairPreparer(
            scope = scope,
            analysisFor = { analyses.getValue(it) },
            analysisUpdates = MutableSharedFlow(),
            songMapFor = { id, analysis -> SongMaps.fromAnalysis(id, analysis) },
            canUseStems = { false },
            planSelector = TransitionPlanSelector { input ->
                val plan = testPlan()
                val prep = ChoreoSessionGlue.Prep(
                    plan, null, null, ChoreoCaps.ALL and ChoreoCaps.STEMS.inv(), input.djLevel,
                    com.music.bitchord.playback.smart.choreo.StructureView.best(input.outSongMap, input.outAnalysis),
                    com.music.bitchord.playback.smart.choreo.StructureView.best(input.inSongMap, input.inAnalysis),
                    "${input.outTrack.id}->${input.inTrack.id}", false, "",
                )
                selectedPlan(input, plan, prep, "S2")
            },
            decodeRegion = ::decodedRegion,
            separateStems = { _, _, _, _, _, _ -> error("Generation tests must not separate stems") },
            capabilities = { ChoreoCaps.ALL and ChoreoCaps.STEMS.inv() },
            mainDispatcher = dispatcher,
            fullPreferredWaitMs = 0L,
        )
    }

    @Test
    fun autoEnergyStaysFrozenAcrossLateAnalysisAndPcmRetryThenManualOverrides() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val worker = Executors.newSingleThreadExecutor()
        val analyses = ConcurrentHashMap(mapOf(
            "A" to usableAnalysis("A").copy(shortTermLufsCurve = List(200) { -25f }),
            "B" to usableAnalysis("B").copy(shortTermLufsCurve = List(200) { -25f }),
        ))
        val plans = AtomicInteger(0)
        val inDecodes = AtomicInteger(0)
        val preparer = pcmRetryPreparer(scope, dispatcher, worker, analyses, plans,
            decodeRegion = { track, from, to, rate ->
                if (track.id == "B" && inDecodes.incrementAndGet() == 1) null
                else decodedRegion(track, from, to, rate)
            })
        try {
            val autoRequest = pcmRetryRequest(21L).copy(
                energyMode = com.music.bitchord.djmix.core.contracts.MixEnergyMode.AUTO, mixEnergy = 50)
            preparer.trigger(autoRequest)
            worker.submit {}.get(4, TimeUnit.SECONDS)
            val initial = requireNotNull(preparer.state.value)
            val energy = initial.mixEnergy
            assertTrue(energy in 1..40)
            assertNotNull(initial.autoEnergyDecision)
            assertEquals(energy, initial.transitionPlanV1?.mixEnergy)
            assertEquals(PrepState.PLANNED, initial.state)
            analyses.replaceAll { _, analysis -> analysis.copy(shortTermLufsCurve = List(200) { -8f }) }
            // A repeated UI request and newly measured loud sections cannot restart this generation.
            preparer.trigger(autoRequest)
            scheduler.runCurrent()
            scheduler.advanceTimeBy(2_500L)
            scheduler.runCurrent()
            worker.submit {}.get(4, TimeUnit.SECONDS)
            val retried = requireNotNull(preparer.state.value)
            assertEquals(PrepState.PREPARED, retried.state)
            assertEquals(21L, retried.generation)
            assertEquals(initial.autoEnergyDecision, retried.autoEnergyDecision)
            assertEquals(energy, retried.transitionPlanV1?.mixEnergy)
            assertEquals(1, plans.get())
            assertNotNull(preparer.snapshotFor("A", "B", mixEnergy = energy))
            assertNull(preparer.snapshotFor("A", "B", mixEnergy = 50))

            preparer.trigger(pcmRetryRequest(22L).copy(mixEnergy = 82, djLevel = DjLevel.FESTIVAL))
            worker.submit {}.get(4, TimeUnit.SECONDS)
            val manual = requireNotNull(preparer.state.value)
            assertEquals(82, manual.mixEnergy)
            assertEquals(82, manual.transitionPlanV1?.mixEnergy)
            assertEquals(DjLevel.FESTIVAL, manual.djLevel)
            assertNull(manual.autoEnergyDecision)
        } finally {
            preparer.release()
            worker.shutdownNow()
            scope.cancel()
        }
    }

    @Test
    fun transientIncompletePcmRetriesAndRecoversWithoutClassicFallback() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val worker = Executors.newSingleThreadExecutor()
        val execution = MixExecutor(PrepOnlyDeckAdapter())
        val analyses = mapOf("A" to usableAnalysis("A"), "B" to usableAnalysis("B"))
        val plans = AtomicInteger(0)
        val outDecodes = AtomicInteger(0)
        val inDecodes = AtomicInteger(0)
        val preparer = pcmRetryPreparer(
            scope, dispatcher, worker, analyses, plans,
            decodeRegion = { track, from, to, rate ->
                if (track.id == "A") {
                    outDecodes.incrementAndGet()
                    decodedRegion(track, from, to, rate)
                } else if (inDecodes.incrementAndGet() == 1) {
                    null
                } else {
                    decodedRegion(track, from, to, rate)
                }
            },
        )
        try {
            preparer.attachExecutionBridge(execution)
            val gen = execution.dispatch(MixEvent.NextKnown(PairKey("A", "B"), 10_000L, CoreDjLevel.CLUB)).first.generation
            preparer.trigger(pcmRetryRequest(gen))
            worker.submit {}.get(4, TimeUnit.SECONDS)
            assertEquals(PrepState.PLANNED, preparer.state.value?.state)
            assertNull(preparer.state.value?.lastRefusalReason)
            assertNotNull(preparer.state.value?.outRegion)
            assertTrue(execution.currentState() !is MixState.Failed)
            val frozenPlanId = requireNotNull(execution.currentState().plan).planId

            scheduler.runCurrent()
            scheduler.advanceTimeBy(2_500L)
            scheduler.runCurrent()
            worker.submit {}.get(4, TimeUnit.SECONDS)

            assertEquals(PrepState.PREPARED, preparer.state.value?.state)
            assertTrue(execution.currentState() !is MixState.Failed)
            assertEquals(frozenPlanId, execution.currentState().plan?.planId)
            assertEquals(1, plans.get())
            assertEquals(1, outDecodes.get())
            assertEquals(2, inDecodes.get())
        } finally {
            preparer.release()
            execution.close()
            scope.cancel()
        }
    }

    @Test
    fun floorRecoveryDecodesMissingPcmInsteadOfAssumingItIsStillInTheResourceCache() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val worker = Executors.newSingleThreadExecutor()
        val analyses = mapOf("A" to usableAnalysis("A"), "B" to usableAnalysis("B"))
        val decoded = CopyOnWriteArrayList<String>()
        val preparer = pcmRetryPreparer(scope, dispatcher, worker, analyses, AtomicInteger(0)) { track, from, to, rate ->
            decoded += track.id
            decodedRegion(track, from, to, rate)
        }
        val previous = TransitionPlanV1(
            planId = "previous", generation = 1, outTrackId = "A", inTrackId = "B",
            djLevel = CoreDjLevel.CLUB, geometry = TransitionGeometry.BRIDGE,
            frozenExitMs = 172_000L, frozenEntryMs = 0L, swapDownbeatMs = 180_000L,
            overlapDurationMs = 16_000L, barDurationMs = 2_000L, recipeId = "S5", recipeName = "fixture",
        )
        try {
            // No preceding preparation: simulate floor recovery after retained PCM was evicted.
            preparer.trigger(pcmRetryRequest(2L).copy(floorFrom = previous))
            worker.submit {}.get(4, TimeUnit.SECONDS)
            assertEquals(listOf("A", "B"), decoded.toList())
            assertNotNull(preparer.state.value?.outRegion)
            assertNotNull(preparer.state.value?.inRegion)
            assertEquals(PrepState.PREPARED, preparer.state.value?.state)
        } finally {
            preparer.release()
            worker.shutdownNow()
            scope.cancel()
        }
    }

    @Test
    fun exhaustedIncompletePcmEventuallyAbandonsWithPcmCoverageIncomplete() {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val worker = Executors.newSingleThreadExecutor()
        val execution = MixExecutor(PrepOnlyDeckAdapter())
        val analyses = mapOf("A" to usableAnalysis("A"), "B" to usableAnalysis("B"))
        val plans = AtomicInteger(0)
        val preparer = pcmRetryPreparer(
            scope, dispatcher, worker, analyses, plans,
            decodeRegion = { _, _, _, _ -> null },
        )
        try {
            preparer.attachExecutionBridge(execution)
            val gen = execution.dispatch(MixEvent.NextKnown(PairKey("A", "B"), 10_000L, CoreDjLevel.CLUB)).first.generation
            preparer.trigger(pcmRetryRequest(gen))
            worker.submit {}.get(4, TimeUnit.SECONDS)
            assertEquals(PrepState.PLANNED, preparer.state.value?.state)
            assertTrue(execution.currentState() !is MixState.Failed)

            for (delayMs in longArrayOf(2_500L, 4_000L, 6_000L)) {
                scheduler.runCurrent()
                scheduler.advanceTimeBy(delayMs)
                scheduler.runCurrent()
                worker.submit {}.get(4, TimeUnit.SECONDS)
                assertEquals(PrepState.PLANNED, preparer.state.value?.state)
                assertTrue(execution.currentState() !is MixState.Failed)
            }
            scheduler.runCurrent()
            scheduler.advanceTimeBy(8_000L)
            scheduler.runCurrent()
            worker.submit {}.get(4, TimeUnit.SECONDS)

            assertEquals(PrepState.IDLE, preparer.state.value?.state)
            assertEquals(RefusalReason.PCM_COVERAGE_INCOMPLETE, preparer.state.value?.lastRefusalReason)
            val failed = execution.currentState() as MixState.Failed
            assertEquals(RefusalReason.PCM_COVERAGE_INCOMPLETE, failed.reason)
            assertEquals(1, plans.get())
        } finally {
            preparer.release()
            execution.close()
            scope.cancel()
        }
    }

    @Test
    fun computeDecodeWindowsKeepsSeekPaddingWhenCoreSpanExceeds40Seconds() {
        val beat = 0.5
        val outStart = 80.0
        val plan = LoopMix.Plan(
            out = LoopMix.Pick(outStart, outStart + 8.0, 4, beat, 120.0, 0.0, LoopMix.Check.MASK),
            inn = LoopMix.Pick(8.0, 16.0, 4, beat, 120.0, 0.0, LoopMix.Check.MASK),
            fold = 1.0,
            enterBars = 4,
            rampBars = 4,
            exitBars = 4,
            totalBars = 24,
            outLoops = false,
            inLoops = false,
        )
        val outA = usableAnalysis("A", bpm = 120.0, duration = 400.0)
        val inA = usableAnalysis("B", bpm = 120.0, duration = 400.0)
        val bounds = LoopMixSession.decodeRequirements(plan, 8_000, outA, inA, level = DjLevel.CLUB)
        assertTrue(bounds.outTo - bounds.outFrom > AutomixV2Choreo.MAX_STEM_REGION_SEC)
        val capped = StemWindowPlanner.paddedWindow(bounds.outFrom, bounds.outTo, 4.0, 400.0)
        assertEquals(bounds.outTo - bounds.outFrom, capped.second - capped.first, 1e-6)
        val (outWin, inWin) = StemWindowPlanner.computeDecodeWindows(
            effectivePlan = plan,
            exitWindowSec = null,
            entryCueSec = plan.inn.loopStart,
            outDurationSec = 400.0,
            inDurationSec = 400.0,
            outAnalysis = outA,
            inAnalysis = inA,
            sampleRate = 8_000,
            level = DjLevel.CLUB,
        )
        assertTrue(outWin.first < bounds.outFrom - 0.5)
        assertTrue(outWin.second > bounds.outTo + 0.5)
        assertTrue(outWin.second - outWin.first > capped.second - capped.first + 1.0)
        assertTrue(inWin.first < bounds.inFrom - 0.5)
        assertTrue(inWin.second > bounds.inTo)
    }

    private fun pcmRetryRequest(gen: Long) = PrepRequest(
        PrepTrack("A", 200.0),
        PrepTrack("B", 200.0),
        DjLevel.CLUB,
        positionSec = 10.0,
        sampleRate = 8_000,
        machineGeneration = gen,
    )

    private fun pcmRetryPreparer(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        worker: java.util.concurrent.ExecutorService,
        analyses: Map<String, TrackAnalysis>,
        plans: AtomicInteger,
        decodeRegion: (PrepTrack, Double, Double, Int) -> LoopRegion?,
    ): PairPreparer = PairPreparer(
        scope = scope,
        analysisFor = { analyses.getValue(it) },
        analysisUpdates = MutableSharedFlow(),
        canUseStems = { false },
        capabilities = { 0 },
        songMapFor = { id, analysis -> SongMaps.fromAnalysis(id, analysis) },
        positionSecProvider = { 10.0 },
        planSelector = TransitionPlanSelector { input ->
            plans.incrementAndGet()
            selectedTestPlan(input, testPlan(), "S5")
        },
        decodeRegion = decodeRegion,
        separateStems = { _, _, _, _, _, _ -> error("PCM retry tests must not separate stems") },
        mainDispatcher = dispatcher,
        executor = worker,
        fullStructureWaitMs = 0L,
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
