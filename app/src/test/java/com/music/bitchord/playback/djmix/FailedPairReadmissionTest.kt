package com.music.bitchord.playback.djmix

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.djmix.core.contracts.AnalysisLevel
import com.music.bitchord.djmix.core.contracts.DjLevel as CoreDjLevel
import com.music.bitchord.djmix.core.contracts.FailureKind
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.MixMachineConfig
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.PairKey
import com.music.bitchord.playback.smart.choreo.DjLevel as ChoreoDjLevel
import com.music.bitchord.playback.djmix.prep.QueueOccurrence
import com.music.bitchord.playback.loopmix.LoopMixPort
import com.music.bitchord.playback.smart.TrackAnalysis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * vc111: a cooldown retry of a failed pair used to call `pairPreparer.onTrackStart` directly.
 * That does not re-admit the pair to the machine: `MixMachine.asPrep` is null for `Failed`, so
 * rebuilt AnalysisReady/PlanFrozen/RegionsReady/RendererPrepared events can never promote or arm
 * it and the pair stayed Failed for the rest of the song. The retry must go through `NextKnown`,
 * the same real event path TickEngine uses for WAITING_ON_ANALYSIS recovery, so the reducer bumps
 * the generation and emits exactly one StartPrepare effect.
 *
 * The host is a thin Proxy seam because [PrepCoordinatorHost] inherits ~100 controller callbacks;
 * every component under test (coordinator, MixExecutor, MixMachine, the real mixDeckAdapter and a
 * real PairPreparer) is production code.
 */
class FailedPairReadmissionTest {

    private class Rig : AutoCloseable {
        var now = 100_000L
        private val scope = CoroutineScope(SupervisorJob())
        private val lyricSpans = ConcurrentHashMap<String, LyricSpans>()
        private val port = LoopMixPort().apply {
            precision = true
            channelCount = 2
            sampleRate = 48_000
        }
        private val current = MediaItem.Builder().setMediaId("A").build()
        private val next = MediaItem.Builder().setMediaId("B").build()

        private val player = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "FailedPairReadmissionTest player"
                "getCurrentMediaItem" -> current
                "getCurrentTimeline" -> Timeline.EMPTY
                "getCurrentPosition" -> 12_345L
                "getNextMediaItemIndex" -> 1
                "getCurrentMediaItemIndex" -> 0
                "getMediaItemAt" -> if (args!![0] == 0) current else next
                "getMediaItemCount" -> 2
                "getDuration" -> 200_000L
                "getRepeatMode" -> Player.REPEAT_MODE_OFF
                "getPlaybackState" -> Player.STATE_READY
                "getPlayWhenReady", "isPlaying" -> true
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> C.INDEX_UNSET
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    java.lang.Double.TYPE -> 0.0
                    else -> null
                }
            }
        } as ExoPlayer

        val preparer = PairPreparer(
            scope = scope,
            analysisFor = { id -> TrackAnalysis(status = TrackAnalysis.STATUS_READY, trackId = id) },
            analysisUpdates = MutableSharedFlow(extraBufferCapacity = 1),
            planSelector = TransitionPlanSelector { null },
            decodeRegion = { _, _, _, _ -> null },
            separateStems = { _, _, _, _, _, _ -> null },
        )

        private val active: () -> ExoPlayer = { player }
        private val analysisFor: (MediaItem) -> TrackAnalysis = { TrackAnalysis() }
        private val loopPortOf: (ExoPlayer) -> LoopMixPort? = { port }
        private val versionSwapActive: () -> Boolean = { false }
        private val nowMs: () -> Long = { now }
        private var activeMachineGeneration = 0L

        private val host: PrepCoordinatorHost = Proxy.newProxyInstance(
            PrepCoordinatorHost::class.java.classLoader,
            arrayOf(PrepCoordinatorHost::class.java),
        ) { _, method, args ->
            when (method.name) {
                "equals" -> false
                "hashCode" -> System.identityHashCode(this)
                "toString" -> "FailedPairReadmissionTest host"
                "getActive" -> active
                "getAnalysisFor" -> analysisFor
                "getLoopPortOf" -> loopPortOf
                "getVersionSwapActive" -> versionSwapActive
                "getNowMs" -> nowMs
                "getPairPreparer" -> preparer
                "getMixExecutor" -> executor
                "getLyricSpans" -> lyricSpans
                "getScope" -> scope
                "getPhaseName" -> "TEST"
                "getLoopRegionCached" -> { _: String, _: Int, _: Double, _: Double -> false }
                "isNativeRendererAvailable" -> true
                "getActiveMachineGeneration" -> activeMachineGeneration
                "setActiveMachineGeneration" -> {
                    activeMachineGeneration = args!![0] as Long
                    null
                }
                "configuredFadeMs" -> 8_000L
                "queuedDurationMs" -> 120_000L
                "nextItemDurationMs" -> 120_000L
                "appSettingsMarkerShown" -> false
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    java.lang.Double.TYPE -> 0.0
                    else -> null
                }
            }
        } as PrepCoordinatorHost

        val coordinator: PrepCoordinator = PrepCoordinator(host)

        /** Same token production derives from the player; the machine must see this pair identity. */
        fun occurrenceToken(): String = QueueOccurrence.token(player)

        val startPrepareGenerations = ArrayList<Long>()
        private val adapter: MixDeckAdapter = object : MixDeckAdapter by coordinator.mixDeckAdapter {
            override fun startPrepare(
                pair: PairKey,
                generation: Long,
                djLevel: CoreDjLevel,
                positionMs: Long,
                minExitMs: Long?,
                preferNoStemVariant: Boolean,
                excludedRecipeIds: Set<String>,
            ) {
                startPrepareGenerations += generation
                coordinator.mixDeckAdapter.startPrepare(
                    pair, generation, djLevel, positionMs, minExitMs, preferNoStemVariant, excludedRecipeIds,
                )
            }
        }

        val executor: MixExecutor = MixExecutor(deckAdapter = adapter, config = MixMachineConfig.DEFAULT)

        private val savedSmartFade = AppSettings.smartFadeEnabled.value
        private val savedLevel = AppSettings.automixDjLevel.value

        init {
            AppSettings.smartFadeEnabled.value = true
            AppSettings.automixDjLevel.value = ChoreoDjLevel.SUBTLE
        }

        fun driveToFailed(pair: PairKey): Long {
            val preparing = executor.dispatch(
                MixEvent.NextKnown(pair, positionMs = 10_000L, djLevel = CoreDjLevel.SUBTLE),
            ).first
            assertTrue(preparing is MixState.Preparing)
            val generation = preparing.generation
            val failed = executor.dispatch(
                MixEvent.RendererError(
                    FailureKind.RENDERER_PREPARE_ERROR,
                    "terminal refusal",
                    recoverable = false,
                    generation = generation,
                ),
            ).first
            assertTrue(failed is MixState.Failed)
            return generation
        }

        override fun close() {
            AppSettings.smartFadeEnabled.value = savedSmartFade
            AppSettings.automixDjLevel.value = savedLevel
            preparer.release()
            scope.cancel()
            executor.close()
            kotlinx.coroutines.runBlocking { executor.awaitClosed() }
        }
    }

    @Test
    fun failedPairRetryReAdmitsCurrentPairWithANewGenerationThroughTheReducer() = Rig().use { rig ->
        val pair = PairKey("A", "B", rig.occurrenceToken())
        val failedGeneration = rig.driveToFailed(pair)

        // Prove the diagnosis: prep completion events for the failed generation cannot promote it.
        val stale = rig.executor.dispatch(
            MixEvent.AnalysisReady("A", AnalysisLevel.FULL, generation = failedGeneration),
        ).first
        assertTrue(stale is MixState.Failed)

        val startsBeforeRetry = rig.startPrepareGenerations.size

        // First observation only records the failure; the cooldown has not elapsed yet.
        rig.now = 100_000L
        rig.coordinator.notifyPairPreparer()
        assertTrue(rig.executor.currentState() is MixState.Failed)

        // Cooldown elapsed: the retry must re-admit the same pair with a NEW generation.
        rig.now = 108_000L
        rig.coordinator.notifyPairPreparer()

        val retried = rig.executor.currentState()
        assertTrue("retry must re-admit through NextKnown, not a bare preparer call", retried is MixState.Preparing)
        assertEquals("old generation must be abandoned", failedGeneration + 1L, retried.generation)
        assertEquals(pair, retried.pair)
        assertEquals("exactly one StartPrepare effect for the re-admission", 1,
            rig.startPrepareGenerations.size - startsBeforeRetry)
        assertEquals("StartPrepare carries the new generation",
            failedGeneration + 1L, rig.startPrepareGenerations.last())
        assertEquals("the real preparer was re-triggered at the new generation",
            retried.generation, rig.preparer.state.value?.generation)

        // An old-generation event cannot hijack the freshly admitted generation.
        val afterStale = rig.executor.dispatch(
            MixEvent.AnalysisReady("A", AnalysisLevel.FULL, generation = failedGeneration),
        ).first
        assertSame(retried, afterStale)
    }

    @Test
    fun retryHonoursCooldownAttemptCapAndCurrentPair() = Rig().use { rig ->
        val pair = PairKey("A", "B", rig.occurrenceToken())
        rig.driveToFailed(pair)

        rig.now = 100_000L
        rig.coordinator.notifyPairPreparer()
        rig.now = 108_000L
        rig.coordinator.notifyPairPreparer()
        val admitted = rig.executor.currentState() as MixState.Preparing
        val startsAfterRetry = rig.startPrepareGenerations.size

        // Still inside the next cooldown window: no second re-admission.
        rig.now = 115_000L
        rig.coordinator.notifyPairPreparer()
        assertSame(admitted, rig.executor.currentState())
        assertEquals(startsAfterRetry, rig.startPrepareGenerations.size)
    }
}
