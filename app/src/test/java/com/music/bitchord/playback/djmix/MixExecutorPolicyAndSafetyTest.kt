package com.music.bitchord.playback.djmix

import androidx.media3.common.PlaybackException
import com.music.bitchord.djmix.core.contracts.DeckTarget
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.FailureKind
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.learning.TasteModel
import com.music.bitchord.djmix.core.learning.TasteSignal
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.MixStateKind
import com.music.bitchord.djmix.core.machine.PairKey
import com.music.bitchord.playback.djmix.diagnostics.FlagsSnapshot
import com.music.bitchord.playback.djmix.diagnostics.TelemetryV3Writer
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TransitionStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class MixExecutorPolicyAndSafetyTest {

    @Test
    fun soloPlayerErrorPreservesPreparingAndReadyMixes() {
        val executor = MixExecutor(Adapter())
        val bailCalls = mutableListOf<Boolean>()
        val coordinator = errorCoordinator(executor, "IDLE", bailCalls)
        try {
            val preparing = executor.dispatch(MixEvent.NextKnown(PairKey("out", "in"))).first
            assertTrue(preparing is MixState.Preparing)
            coordinator.listener.onPlayerError(playerError())
            assertSame(preparing, executor.currentState())
            assertTrue(bailCalls.isEmpty())

            val ready = prepareRenderer(executor)
            coordinator.listener.onPlayerError(playerError())
            assertSame(ready, executor.currentState())
            assertTrue(bailCalls.isEmpty())
        } finally {
            executor.close()
        }
    }

    @Test
    fun playerErrorFailsAndBailsWhenControllerOrMachineIsMixing() {
        val cases = listOf(
            Triple("FADING", MixStateKind.READY, emptyList()),
            Triple("LOOP_RUNNING", MixStateKind.READY, emptyList()),
            Triple("IDLE", MixStateKind.ARMED, listOf(8_000L)),
            Triple("IDLE", MixStateKind.RUNNING, listOf(8_000L, 10_000L)),
            Triple("IDLE", MixStateKind.HANDING_OVER, listOf(8_000L, 10_000L, 11_000L)),
        )
        for ((phase, stateKind, ticks) in cases) {
            val executor = MixExecutor(Adapter())
            val bailCalls = mutableListOf<Boolean>()
            val coordinator = errorCoordinator(executor, phase, bailCalls)
            try {
                executor.dispatch(MixEvent.NextKnown(PairKey("out", "in")))
                prepareRenderer(executor)
                ticks.forEach { executor.dispatch(MixEvent.Tick(it)) }
                assertEquals(phase, stateKind, executor.currentState().stateKind)

                val error = playerError()
                coordinator.listener.onPlayerError(error)
                val failed = executor.currentState() as MixState.Failed
                assertEquals(FailureKind.RENDERER_RUNTIME_ERROR, failed.kind)
                assertEquals(error.message, failed.message)
                assertEquals(listOf(false), bailCalls)
            } finally {
                executor.close()
            }
        }
    }

    @Test
    fun concurrentLegacyOverridesCannotMutateRecipeWeightsOrInvokeLegacyCallbacks() {
        val model = TasteModel()
        val callbacks = AtomicLong()
        val callbackLockFree = AtomicBoolean(true)
        lateinit var executor: MixExecutor
        executor = MixExecutor(
            deckAdapter = Adapter(),
            tasteModel = model,
            flagsProvider = { FlagsSnapshot.defaults() },
            learningPolicyProvider = { true },
            tasteCallbackDispatcher = Dispatchers.IO,
            onTasteStateChanged = {
                val completed = CountDownLatch(1)
                Thread { executor.currentState(); completed.countDown() }.start()
                if (!completed.await(2, TimeUnit.SECONDS)) callbackLockFree.set(false)
                callbacks.incrementAndGet()
            },
        )
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        repeat(6) { worker ->
            pool.execute {
                start.await()
                repeat(20) { index ->
                    if ((worker + index) % 2 == 0) executor.recordUserTasteOverride(true, "S1")
                    else executor.recordUserTasteOverride(false, "S1")
                    if (index % 10 == 0) executor.dispatch(MixEvent.NextKnown(PairKey("out", "in"), index.toLong()))
                }
            }
        }
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        assertEquals(0L, callbacks.get())
        assertTrue(model.recipeWeights().isEmpty())
        assertTrue(model.genreWeights().isEmpty())
        executor.close()
    }

    @Test
    fun earlySkipCountsAtInclusiveFiveSecondPostMixBoundaryOnly() {
        fun weight(delayAfterDoneMs: Long): Double {
            val clock = AtomicLong(1_000L)
            val model = TasteModel()
            var signals = 0
            val executor = MixExecutor(Adapter(), tasteModel = model, clockMs = clock::get, monotonicClockMs = clock::get,
                onContextFeedback = { _, _, signal, _, _, _, _ -> if (signal == com.music.bitchord.djmix.core.learning.TasteSignal.EarlySkipWithin15s) signals++ })
            completeMix(executor)
            clock.addAndGet(delayAfterDoneMs)
            executor.dispatch(MixEvent.UserSkip)
            assertTrue(model.recipeWeights().isEmpty())
            val result = signals.toDouble()
            executor.close()
            return result
        }
        assertEquals(1.0, weight(5_000L), 0.0)
        assertEquals(0.0, weight(5_001L), 0.0)
        assertEquals(0.0, weight(15_000L), 0.0)
        assertEquals(0.0, weight(-1L), 0.0)
    }

    @Test
    fun nativeEngineSkipsAreSuppressedDuringRapidBrowsing() {
        val clock = AtomicLong(1_000L)
        val signals = mutableListOf<String>()
        val executor = MixExecutor(
            Adapter(), tasteModel = TasteModel(), clockMs = clock::get, monotonicClockMs = clock::get,
            onContextFeedback = { _, _, signal, _, _, _, _ -> signals += signal.name },
        )
        val frozen = plan(1)
        repeat(3) { executor.recordEngineFeedback(frozen, com.music.bitchord.djmix.core.learning.TasteSignal.EarlySkipWithin15s) }
        assertEquals(listOf("EarlySkipWithin15s", "EarlySkipWithin15s"), signals)
        clock.addAndGet(10_001L)
        executor.recordEngineFeedback(frozen, com.music.bitchord.djmix.core.learning.TasteSignal.EarlySkipWithin15s)
        executor.recordEngineFeedback(frozen, com.music.bitchord.djmix.core.learning.TasteSignal.TransitionReplay)
        assertEquals(listOf("EarlySkipWithin15s", "EarlySkipWithin15s", "EarlySkipWithin15s", "TransitionReplay"), signals)
        executor.close()
    }

    @Test
    fun remixRejectionIsNeverBurstSuppressed() {
        val clock = AtomicLong(1_000L)
        val signals = mutableListOf<String>()
        val executor = MixExecutor(
            Adapter(), tasteModel = TasteModel(), clockMs = clock::get, monotonicClockMs = clock::get,
            onContextFeedback = { _, _, signal, _, _, _, _ -> signals += signal.name },
        )
        val frozen = plan(1)
        repeat(3) { executor.recordEngineFeedback(frozen, TasteSignal.EarlySkipWithin15s) }
        executor.recordRemixRejection(frozen)
        executor.recordRemixRejection(frozen)
        executor.recordEngineFeedback(frozen, TasteSignal.EarlySkipWithin15s)
        assertEquals(
            listOf("EarlySkipWithin15s", "EarlySkipWithin15s", "RemixRejected", "RemixRejected"),
            signals,
        )
        executor.close()
    }

    @Test
    fun cleanCompletionCountsAtFifteenSecondBoundaryOnly() {
        fun playedThrough(delayAfterDoneMs: Long): Double {
            val clock = AtomicLong(1_000L)
            var signals = 0
            val executor = MixExecutor(
                Adapter(), tasteModel = TasteModel(), clockMs = clock::get, monotonicClockMs = clock::get,
                onContextFeedback = { _, _, signal, _, _, _, _ ->
                    if (signal == TasteSignal.PostMixPlayedThrough) signals++
                },
            )
            completeMix(executor)
            clock.addAndGet(delayAfterDoneMs)
            executor.dispatch(MixEvent.Tick(20_000L))
            val result = signals.toDouble()
            executor.close()
            return result
        }
        assertEquals(1.0, playedThrough(15_000L), 0.0)
        assertEquals(0.0, playedThrough(14_999L), 0.0)
    }

    @Test
    fun postCompletionSkipsAreSuppressedDuringRapidBrowsing() {
        val clock = AtomicLong(1_000L)
        var signals = 0
        val executor = MixExecutor(
            Adapter(), tasteModel = TasteModel(), clockMs = clock::get, monotonicClockMs = clock::get,
            onContextFeedback = { _, _, signal, _, _, _, _ ->
                if (signal == TasteSignal.EarlySkipWithin15s) signals++
            },
        )
        repeat(3) {
            completeMix(executor)
            executor.dispatch(MixEvent.UserSkip)
        }
        assertEquals(2, signals)
        executor.close()
    }

    @Test
    fun repeatedPreExitSeeksRearmTheSameRendererWithoutCancellingPreparation() {
        val adapter = Adapter()
        val executor = MixExecutor(adapter)
        try {
            val preparing = executor.dispatch(MixEvent.NextKnown(PairKey("out", "in"))).first as MixState.Preparing
            val frozen = plan(preparing.generation, recipe = "F3", frozenExitMs = 28_000L)
            executor.dispatch(MixEvent.PlanFrozen(frozen, frozen.generation))
            executor.dispatch(MixEvent.RegionsReady(frozen.planId, frozen.generation))
            executor.dispatch(MixEvent.RendererPrepared(frozen.planId, frozen.generation))
            val preparedActions = adapter.preparationActions.toList()

            repeat(3) {
                assertEquals(frozen, (executor.dispatch(MixEvent.UserSeek(23_000L)).first as MixState.Ready).plan)
                assertEquals(frozen, (executor.dispatch(MixEvent.Tick(23_000L)).first as MixState.Armed).plan)
                val rewound = executor.dispatch(MixEvent.UserSeek(8_000L)).first as MixState.Ready
                assertEquals(frozen, rewound.plan)
                assertEquals(frozen.generation, rewound.generation)
                assertTrue(rewound.rendererPrepared)
                assertTrue(executor.dispatch(MixEvent.Tick(8_000L)).first is MixState.Ready)
            }
            assertEquals(preparedActions, adapter.preparationActions)
            assertEquals(List(3) { frozen.planId to frozen.generation }, adapter.arms)
            assertEquals(adapter.arms, adapter.disarms)
        } finally {
            executor.close()
        }
    }

    @Test
    fun recipeIdentityOverridesGenericCrossfadeEvenWhenNameIsMissingOrStale() {
        assertEquals("Stem Shuffle", vc105MoveProfile("F3", "Crossfade"))
        assertEquals("Acapella Ride", vc105MoveProfile("C3", "Classic crossfade"))
        assertEquals("Bass Swap", vc105MoveProfile("S2", null))
        assertEquals("Breakdown Blend", vc105MoveProfile("S6", "Crossfade"))
        assertEquals("4-Bar Loop Carry", vc105MoveProfile("F_LOOP_CARRY", null, overlapBars = 4))
        assertEquals("Pitch Morph", vc105MoveProfile("NEW_DJ_MOVE", "Crossfade", fxNames = listOf("Pitch Morph")))
    }

    @Test
    fun classicRecoveryPrefersBeatmatchedDjBlendWhenFrozenPlanFails() {
        val outA = TrackAnalysis(
            trackId = "out",
            status = TrackAnalysis.STATUS_READY,
            quality = TrackAnalysis.QUALITY_FULL,
            duration = 200.0,
            bpm = 120.0,
            beatInterval = 0.5,
            beatConfidence = 0.9,
            key = "8A",
            keyConfidence = 0.9,
        )
        val inA = TrackAnalysis(
            trackId = "in",
            status = TrackAnalysis.STATUS_READY,
            quality = TrackAnalysis.QUALITY_FULL,
            duration = 200.0,
            bpm = 126.0,
            beatInterval = 60.0 / 126.0,
            beatConfidence = 0.9,
            key = "8A",
            keyConfidence = 0.9,
        )
        val recovered = BailFallbackHandler.selectClassicRecoveryPlan(
            currentAnalysis = outA,
            nextAnalysis = inA,
            bothAnalyzed = true,
            coarseDecline = false,
            recoveryRequired = true,
            startMs = 170_000L,
            outEndMs = 186_000L,
            fadeMs = 16_000L,
            inCueMs = 8_000L,
            beatSec = 0.5,
            reason = "renderer_unavailable",
        )
        assertEquals(TransitionStyle.DJ_BLEND, recovered.transitionStyle)
        assertTrue(recovered.bassSwap)
        assertEquals(120.0 / 126.0, recovered.incomingPlaybackRate, 1e-4)
        assertEquals(1.0, recovered.outgoingPlaybackRate, 1e-6)
        assertTrue(recovered.mixSummary.startsWith("Bass swap"))
    }

    @Test
    fun backwardsSeekDuringRunningBlendAddsOneNegativeSignal() {
        val model = TasteModel()
        val signals = mutableListOf<String>()
        val executor = MixExecutor(Adapter(), tasteModel = model, onContextFeedback = { id, generation, signal, _, from, to, _ ->
            signals += "$id:$generation:$signal:$from:$to"
        })
        startRunning(executor)
        assertTrue(executor.currentState() is MixState.Running)
        executor.dispatch(MixEvent.UserSeek(9_999L))
        assertEquals(0.0, model.adjustmentFor("S1"), 0.0)
        assertEquals(1, signals.size)
        assertTrue(signals.single().contains("SeekBackDuringMix:10000:9999"))
        assertEquals(0, model.consecutivePlaythroughs("S1"))
        assertTrue(executor.currentState() is MixState.Done)
        executor.close()
    }

    @Test
    fun skipWithinFifteenSecondsOfFrozenMixEndCountsOnce() {
        val model = TasteModel()
        var signals = 0
        val executor = MixExecutor(Adapter(), tasteModel = model, onContextFeedback = { _, _, _, _, _, _, _ -> signals++ })
        completeMix(executor)
        executor.dispatch(MixEvent.UserSkip)
        executor.dispatch(MixEvent.UserSkip)
        assertEquals(0.0, model.adjustmentFor("S1"), 0.0)
        assertEquals(1, signals)
        executor.close()
    }

    @Test
    fun completedMixesAloneTeachNoPreference() {
        // A mix that simply plays through (often unattended) is not evidence the listener liked it;
        // rewarding it made whatever won most often win more (owner phones: C2 pinned at +0.30).
        val model = TasteModel()
        val executor = MixExecutor(Adapter(), tasteModel = model)
        repeat(3) { completeMix(executor) }
        assertEquals(0.0, model.adjustmentFor("S1"), 0.0)
        val state = executor.currentState()
        assertTrue(state is MixState.Done)
        executor.dispatch(MixEvent.HandoverComplete)
        assertEquals(0.0, model.adjustmentFor("S1"), 0.0)
        executor.close()
    }

    @Test
    fun safeModeAndExplicitlyDisabledRecipeRefuseAtPlanFreeze() {
        val safe = MixExecutor(Adapter(), flagsProvider = { FlagsSnapshot(safeMode = true) })
        val preparing = safe.dispatch(MixEvent.NextKnown(PairKey("out", "in"))).first as MixState.Preparing
        safe.dispatch(MixEvent.PlanFrozen(plan(preparing.generation, recipe = "S2"), preparing.generation))
        assertTrue(safe.currentState() is MixState.Failed)
        safe.close()

        val disabled = MixExecutor(Adapter(), flagsProvider = { FlagsSnapshot(disabledRecipeIds = setOf("S1")) })
        val second = disabled.dispatch(MixEvent.NextKnown(PairKey("out", "in"))).first as MixState.Preparing
        disabled.dispatch(MixEvent.PlanFrozen(plan(second.generation), second.generation))
        assertTrue(disabled.currentState() is MixState.Failed)
        disabled.close()

        val geometry = MixExecutor(Adapter(), flagsProvider = { FlagsSnapshot(safeMode = true) })
        val third = geometry.dispatch(MixEvent.NextKnown(PairKey("out", "in"))).first as MixState.Preparing
        geometry.dispatch(MixEvent.PlanFrozen(plan(third.generation, geometry = TransitionGeometry.LOOP), third.generation))
        assertTrue(geometry.currentState() is MixState.Failed)
        geometry.close()
    }

    @Test
    fun canonicalRecipeCannotBeReacceptedWhenRemixExcludedItsExactStringId() {
        val executor = MixExecutor(Adapter())
        try {
            val first = executor.dispatch(MixEvent.NextKnown(PairKey("out", "in"))).first as MixState.Preparing
            val frozen = plan(first.generation, recipe = "S6", frozenExitMs = 28_000L)
            executor.dispatch(MixEvent.PlanFrozen(frozen, first.generation))
            executor.dispatch(MixEvent.RegionsReady(frozen.planId, first.generation))
            executor.dispatch(MixEvent.RendererPrepared(frozen.planId, first.generation))
            assertTrue(executor.currentState() is MixState.Ready)
            val remix = executor.dispatch(MixEvent.RemixRequested).first as MixState.Preparing
            assertTrue("canonical ID must remain an exact string", "S6" in remix.excludedRecipeIds)
            executor.dispatch(MixEvent.PlanFrozen(plan(remix.generation, recipe = "S6", frozenExitMs = 28_000L), remix.generation))
            assertTrue("a lossy legacy exclusion adapter must fail closed", executor.currentState() is MixState.Failed)
        } finally { executor.close() }
    }

    @Test
    fun tickWithoutElapsedTimeUsesMonotonicClockForPrepTimeout() {
        val clock = AtomicLong(1_000L)
        val executor = MixExecutor(Adapter(), monotonicClockMs = clock::get)
        try {
            executor.dispatch(MixEvent.NextKnown(PairKey("out", "in")))
            executor.dispatch(MixEvent.Tick(positionMs = 0L, elapsedMs = null))
            val preparing = executor.currentState() as MixState.Preparing
            assertEquals(1_000L, preparing.planlessSinceMs ?: -1L)
            clock.addAndGet(com.music.bitchord.djmix.core.machine.MixMachineConfig.DEFAULT.planlessPrepDeadlineMs)
            executor.dispatch(MixEvent.Tick(positionMs = 0L, elapsedMs = null))
            assertTrue("A stationary playback clock must not pin prep", executor.currentState() is MixState.Failed)
        } finally { executor.close() }
    }

    @Test
    fun adapterReceivesNaturalIntentOnlyForCompletedHandover() {
        val natural = Adapter()
        val executor = MixExecutor(natural)
        try {
            completeMix(executor)
            assertEquals(listOf(true), natural.retireNaturalFlags)
        } finally {
            executor.close()
        }

        val interrupted = Adapter()
        val interruptedExecutor = MixExecutor(interrupted)
        try {
            startRunning(interruptedExecutor)
            interruptedExecutor.dispatch(MixEvent.Tick(11_000L))
            assertTrue(interruptedExecutor.currentState() is MixState.HandingOver)
            interruptedExecutor.dispatch(MixEvent.UserSkip)
            assertEquals(listOf(false), interrupted.retireNaturalFlags)
        } finally {
            interruptedExecutor.close()
        }
    }

    @Test
    fun armStartAndHandoverExceptionsBecomeFailedStateAndStructuredTelemetry() {
        for (failure in listOf(AdapterFailure.ARM, AdapterFailure.START, AdapterFailure.HANDOVER)) {
            val root = kotlin.io.path.createTempDirectory("mix-effect-failure").toFile()
            val adapter = Adapter(failure)
            val telemetry = TelemetryV3Writer(File(root, "telemetry"))
            val executor = MixExecutor(adapter, telemetryWriter = telemetry)
            executor.dispatch(MixEvent.NextKnown(PairKey("out", "in")))
            val preparing = executor.currentState() as MixState.Preparing
            executor.dispatch(MixEvent.PlanFrozen(plan(preparing.generation), preparing.generation))
            executor.dispatch(MixEvent.RegionsReady("plan-${preparing.generation}", preparing.generation))
            executor.dispatch(MixEvent.RendererPrepared("plan-${preparing.generation}", preparing.generation))
            executor.dispatch(MixEvent.Tick(8_000L))
            if (failure == AdapterFailure.HANDOVER) {
                executor.dispatch(MixEvent.Tick(10_000L))
                executor.dispatch(MixEvent.Tick(11_000L))
            } else if (failure == AdapterFailure.START) {
                executor.dispatch(MixEvent.Tick(10_000L))
            }
            runBlocking { withTimeout(2_000L) { executor.flushTelemetryAsync().await() } }
            assertTrue("$failure must roll back", executor.currentState() is MixState.Failed)
            assertTrue(
                "$failure telemetry detail",
                telemetry.recentRecords().any { it.eventType.name == "MIX_FAILED" && it.detail.orEmpty().contains("${failure.name.lowercase()}_failed") },
            )
            executor.close()
        }
    }

    private fun completeMix(executor: MixExecutor) {
        startRunning(executor)
        executor.dispatch(MixEvent.Tick(11_000L))
        assertTrue(executor.currentState() is MixState.HandingOver)
        executor.dispatch(MixEvent.HandoverComplete)
        assertTrue(executor.currentState() is MixState.Done)
        executor.dispatch(MixEvent.HandoverComplete)
    }

    private fun startRunning(executor: MixExecutor) {
        val state = executor.currentState()
        val preparing = if (state is MixState.Preparing) state else executor.dispatch(MixEvent.NextKnown(PairKey("out", "in"))).first as MixState.Preparing
        if (preparing.plan == null) executor.dispatch(MixEvent.PlanFrozen(plan(preparing.generation), preparing.generation))
        executor.dispatch(MixEvent.RegionsReady("plan-${preparing.generation}", preparing.generation))
        executor.dispatch(MixEvent.RendererPrepared("plan-${preparing.generation}", preparing.generation))
        if (executor.currentState() is MixState.Ready) executor.dispatch(MixEvent.Tick(8_000L))
        if (executor.currentState() is MixState.Armed) executor.dispatch(MixEvent.Tick(10_000L))
    }

    private fun errorCoordinator(executor: MixExecutor, phase: String, bailCalls: MutableList<Boolean>): PrepCoordinator {
        val host = Proxy.newProxyInstance(
            PrepCoordinatorHost::class.java.classLoader,
            arrayOf(PrepCoordinatorHost::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getMixExecutor" -> executor
                "getPhaseName" -> phase
                "bail" -> {
                    bailCalls += args!!.single() as Boolean
                    null
                }
                else -> error("Unexpected host call: ${method.name}")
            }
        } as PrepCoordinatorHost
        return PrepCoordinator(host)
    }

    private fun playerError() = PlaybackException("Unexpected runtime error", null, PlaybackException.ERROR_CODE_UNSPECIFIED)

    private fun prepareRenderer(executor: MixExecutor): MixState.Ready {
        val frozen = plan(executor.currentState().generation)
        executor.dispatch(MixEvent.PlanFrozen(frozen, frozen.generation))
        executor.dispatch(MixEvent.RegionsReady(frozen.planId, frozen.generation))
        return executor.dispatch(MixEvent.RendererPrepared(frozen.planId, frozen.generation)).first as MixState.Ready
    }

    private fun plan(
        generation: Long,
        recipe: String = "S1",
        geometry: TransitionGeometry = TransitionGeometry.STRAIGHT,
        frozenExitMs: Long = 10_000L,
    ) = TransitionPlanV1(
        planId = "plan-$generation", generation = generation, outTrackId = "out", inTrackId = "in",
        djLevel = DjLevel.SUBTLE, geometry = geometry, frozenExitMs = frozenExitMs, frozenEntryMs = 2_000L,
        swapDownbeatMs = frozenExitMs + 500L, overlapDurationMs = 1_000L, barDurationMs = 500L,
        recipeId = recipe, recipeName = recipe,
    )

    private enum class AdapterFailure { NONE, ARM, START, HANDOVER }

    private class Adapter(private val failure: AdapterFailure = AdapterFailure.NONE) : MixDeckAdapter {
        val preparationActions = mutableListOf<String>()
        val arms = mutableListOf<Pair<String, Long>>()
        val disarms = mutableListOf<Pair<String, Long>>()
        val retireNaturalFlags = mutableListOf<Boolean>()

        override fun startPrepare(pair: PairKey, generation: Long, djLevel: DjLevel, positionMs: Long, minExitMs: Long?, preferNoStemVariant: Boolean, excludedRecipeIds: Set<String>) { preparationActions += "start:$generation" }
        override fun cancelPrepare(generation: Long) { preparationActions += "cancel:$generation" }
        override fun prepareRendererOffThread(planId: String, generation: Long, useNoStemVariant: Boolean) { preparationActions += "prepare:$planId:$generation" }
        override fun armTransition(planId: String, generation: Long, atMs: Long, btLatencyOffsetMs: Long) {
            if (failure == AdapterFailure.ARM) error("arm device rejected")
            arms += planId to generation
        }
        override fun disarmTransition(planId: String, generation: Long) { disarms += planId to generation }
        override fun startTransition(planId: String, generation: Long) {
            if (failure == AdapterFailure.START) error("start device rejected")
        }
        override fun pauseBothInSync(generation: Long, byUser: Boolean) = Unit
        override fun resumeBothInSync(generation: Long) = Unit
        override fun retireDeck(deck: DeckTarget, generation: Long, preserveSurvivor: Boolean) =
            retireDeck(deck, generation, preserveSurvivor, naturalHandover = false)

        override fun retireDeck(deck: DeckTarget, generation: Long, preserveSurvivor: Boolean, naturalHandover: Boolean) {
            retireNaturalFlags += naturalHandover
            preparationActions += "retire:$deck:$generation"
        }
        override fun completeHandover(planId: String, generation: Long) {
            if (failure == AdapterFailure.HANDOVER) error("handover device rejected")
        }
    }
}
