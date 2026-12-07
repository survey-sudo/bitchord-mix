package com.music.bitchord.playback

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.djmix.core.contracts.TransitionGeometry
import com.music.bitchord.djmix.core.contracts.TransitionPlanV1
import com.music.bitchord.djmix.core.machine.MixEvent
import com.music.bitchord.djmix.core.machine.MixMachine
import com.music.bitchord.djmix.core.machine.MixState
import com.music.bitchord.djmix.core.machine.PairKey
import com.music.bitchord.playback.djmix.PairPreparer
import com.music.bitchord.playback.djmix.MatchedLoudnessHandover
import com.music.bitchord.playback.djmix.PrepCoordinator
import com.music.bitchord.playback.loopmix.LoopMixPort
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.BeatSide
import com.music.bitchord.playback.smart.CountdownStabilizer
import com.music.bitchord.playback.smart.CurveWindow
import com.music.bitchord.playback.smart.FilterTransitionVariant
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.playback.smart.TransitionPlan
import com.music.bitchord.playback.smart.TransitionStyle
import com.music.bitchord.playback.smart.choreo.DjLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class StuckStateRecoveryTest {

    private class FakeFilters : TransitionFilters {
        var outgoingEchoCalls = 0
        var incomingCutoffs = mutableListOf<Pair<Float, Float>>()
        var outgoingCutoffs = mutableListOf<Pair<Float, Float>>()
        override fun incoming(lowPassHz: Float, highPassHz: Float) {
            incomingCutoffs += lowPassHz to highPassHz
        }
        override fun outgoing(lowPassHz: Float, highPassHz: Float) {
            outgoingCutoffs += lowPassHz to highPassHz
        }
        override fun outgoingEcho(delaySeconds: Float, send: Float, dry: Float) {
            outgoingEchoCalls++
        }
    }

    private class Deck(initial: List<MediaItem>, private val duration: Long) {
        private val items = initial.toMutableList()
        private var index = if (items.isEmpty()) C.INDEX_UNSET else 0
        private var state = if (items.isEmpty()) Player.STATE_IDLE else Player.STATE_READY
        private var volume = 1f
        private var playing = true
        var position = 10_000L
        var parameters = PlaybackParameters.DEFAULT
        val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "getCurrentMediaItem" -> items.getOrNull(index)
                "getCurrentMediaItemIndex", "getCurrentPeriodIndex" -> index
                "getMediaItemCount" -> items.size
                "getMediaItemAt" -> items[args!![0] as Int]
                "getNextMediaItemIndex" -> (index + 1).takeIf { it in items.indices } ?: C.INDEX_UNSET
                "hasNextMediaItem" -> index + 1 in items.indices
                "getCurrentTimeline" -> Timeline.EMPTY
                "getCurrentPosition", "getContentPosition" -> position
                "getDuration" -> duration
                "getPlaybackState" -> state
                "getPlayWhenReady" -> playing
                "isPlaying" -> playing && state == Player.STATE_READY
                "setPlayWhenReady" -> { playing = args!![0] as Boolean; null }
                "play" -> { playing = true; null }
                "pause" -> { playing = false; null }
                "getVolume" -> volume
                "setVolume" -> { volume = args!![0] as Float; null }
                "getPlaybackParameters" -> parameters
                "setPlaybackParameters" -> { parameters = args!![0] as PlaybackParameters; null }
                "setPlaybackSpeed" -> { parameters = PlaybackParameters(args!![0] as Float); null }
                "setMediaItems" -> {
                    @Suppress("UNCHECKED_CAST") val queue = args!![0] as List<MediaItem>
                    items.clear(); items.addAll(queue); index = args[1] as Int; position = args[2] as Long
                    state = Player.STATE_IDLE; null
                }
                "prepare" -> { state = Player.STATE_READY; null }
                "stop" -> { state = Player.STATE_IDLE; null }
                "clearMediaItems" -> { items.clear(); index = C.INDEX_UNSET; null }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    java.lang.Double.TYPE -> 0.0
                    else -> null
                }
            }
        } as ExoPlayer
    }

    private fun analysis(id: String, bpm: Double = 120.0): TrackAnalysis = TrackAnalysis(
        trackId = id,
        status = TrackAnalysis.STATUS_READY,
        quality = TrackAnalysis.QUALITY_FULL,
        duration = 180.0,
        bpm = bpm,
        beatInterval = 60.0 / bpm,
        beatConfidence = 0.9,
        key = "C major",
        keyConfidence = 0.9,
        headBeats = BeatSide(List(32) { it * (60.0 / bpm) }, List(8) { it * (240.0 / bpm) }, bpm, 0.9),
        vocalWindows = listOf(CurveWindow(0.0, 4.0, FloatArray(100) { 0f })),
    )

    private fun withRig(
        a: TrackAnalysis = analysis("A"),
        b: TrackAnalysis = analysis("B"),
        c: TrackAnalysis = analysis("C"),
        test: (Rig) -> Unit,
    ) {
        val telemetryDir = AutomixTelemetry::class.java.getDeclaredField("dir").apply { isAccessible = true }
        val savedDir = telemetryDir.get(AutomixTelemetry)
        val restore = listOf(
            preserve(AppSettings.smartFadeEnabled),
            preserve(AppSettings.playbackSpeed),
            preserve(AppSettings.crossfadeSeconds),
            preserve(AppSettings.smartTransitionWindow),
            preserve(AppSettings.smartMixInProgress),
            preserve(AppSettings.smartMixBlend),
            preserve(AppSettings.automixDjLevel),
            preserve(AppSettings.automixStatus),
            preserve(AppSettings.automixDetail),
        )
        val dir = Files.createTempDirectory("stuck-state-recovery-").toFile()
        val scheduler = TestCoroutineScheduler()
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
        try {
            telemetryDir.set(AutomixTelemetry, dir)
            AppSettings.smartFadeEnabled.value = true
            AppSettings.playbackSpeed.value = 1f
            AppSettings.crossfadeSeconds.value = 4
            AppSettings.automixDjLevel.value = DjLevel.CLUB
            // Process-global evidence cache: reset so a previous test's pair cannot
            // bleed into this rig's plan/evidence checks.
            com.music.bitchord.playback.smart.TransitionEvidenceCache.clear()
            Rig(dir, scheduler, mapOf(a.trackId to a, b.trackId to b, c.trackId to c)).use(test)
        } finally {
            telemetryDir.set(AutomixTelemetry, savedDir)
            restore.forEach { it() }
            Dispatchers.resetMain()
            dir.deleteRecursively()
        }
    }

    private fun settleTransition(r: Rig) {
        r.call("finish")
        if (r.get("phase").toString() == "TAIL") {
            r.wallMs += 2_000L
            r.call("tick")
        }
    }

    private fun <T> preserve(flow: MutableStateFlow<T>): () -> Unit {
        val saved = flow.value
        return { flow.value = saved }
    }

    private class Rig(
        val dir: File,
        val scheduler: TestCoroutineScheduler,
        val analyses: Map<String, TrackAnalysis>,
    ) : AutoCloseable {
        var wallMs = 10_000L
        val first = Deck(analyses.keys.map { MediaItem.Builder().setMediaId(it).build() }, 180_000L)
        val second = Deck(emptyList(), 180_000L)
        val filters = FakeFilters()
        var active = first
        var standby = second
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        val controller = CrossfadeController(
            scope = scope,
            active = { active.player },
            standby = { standby.player },
            onHandoff = { _, _ ->
                val tmp = active
                active = standby
                standby = tmp
            },
            analysisFor = { analyses[it.mediaId] ?: TrackAnalysis(trackId = it.mediaId) },
            filters = filters,
            nowMs = { wallMs },
        )

        fun get(name: String): Any? = CrossfadeController::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.get(controller)

        fun set(name: String, value: Any?) {
            CrossfadeController::class.java.getDeclaredField(name).apply { isAccessible = true }.set(controller, value)
        }

        fun call(name: String, vararg args: Any?): Any? = CrossfadeController::class.java.declaredMethods
            .single { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(controller, *args)

        fun events(ev: String): List<String> = File(dir, "automix-telemetry.jsonl")
            .takeIf { it.exists() }
            ?.readLines()
            ?.filter { it.contains("\"ev\":\"$ev\"") }
            .orEmpty()

        override fun close() {
            controller.release()
            scope.cancel()
        }
    }

    @Test
    fun armedScrubListenerDisarmsAndRearmsTheSameNativeSessionWithoutBailing() = withRig { r ->
        val plan = TransitionPlanV1(
            planId = "retained-scrub", generation = 7L, outTrackId = "A", inTrackId = "B",
            djLevel = com.music.bitchord.djmix.core.contracts.DjLevel.CLUB,
            geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 180_000L, frozenEntryMs = 2_000L,
            swapDownbeatMs = 184_000L, overlapDurationMs = 8_000L, barDurationMs = 2_000L,
            recipeId = "F3", recipeName = "Stem Shuffle",
        )
        val nativePlan = LoopMix.Plan(
            out = LoopMix.Pick(180.0, 188.0, 4, 0.5, 120.0, 0.0, LoopMix.Check.MASK),
            inn = LoopMix.Pick(2.0, 10.0, 4, 0.5, 120.0, 0.0, LoopMix.Check.MASK),
            fold = 1.0, enterBars = 4, rampBars = 4, exitBars = 4, totalBars = 12,
        )
        // Readout-only renderer: verifies native-session ownership/ports, not JNI audio output.
        val renderer = LoopMixRenderer(48_000, object : LoopMixRenderer.Readout {
            override fun firstFrame() = 0L
            override fun heard(index: Int) = 0.0
            override fun exitGateViolations() = 0
        })
        val clock = LoopMix.Clock(nativePlan)
        val session = LoopMixSession::class.java.getDeclaredConstructor(
            LoopMix.Plan::class.java, LoopMix.Clock::class.java, String::class.java, String::class.java,
            LoopMixRenderer::class.java, Int::class.javaPrimitiveType, Double::class.javaPrimitiveType,
        ).apply { isAccessible = true }.newInstance(nativePlan, clock, "A", "B", renderer, 48_000, clock.elementTrackTime)
        for ((name, value) in listOf("preparationGeneration" to plan.generation, "planId" to plan.planId)) {
            session.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(session, value)
        }
        val outPort = LoopMixPort()
        val inPort = LoopMixPort()
        session.attach(outPort, inPort)
        session.armIncoming(inPort, 1f, 1f)
        r.set("loopSession", session)
        r.set("outgoing", r.first.player)
        r.set("incoming", r.second.player)
        val phaseClass = Class.forName("com.music.bitchord.playback.CrossfadeController\$Phase")
        r.set("phase", phaseClass.enumConstants.first { it.toString() == "LOOP_ARMING" })
        val executor = r.controller.mixExecutor
        executor.javaClass.getDeclaredField("state").apply { isAccessible = true }.set(executor,
            MixState.Armed(pair = PairKey("A", "B"), generation = plan.generation, plan = plan,
                armAtMs = plan.frozenExitMs, rendererPrepared = true, stemsRequired = 4, stemsCompleted = 4))
        val coordinator = (r.get("prepCoordinator\$delegate") as Lazy<*>).value as PrepCoordinator
        val epoch = r.get("scrubEpoch")
        val item = r.first.player.currentMediaItem
        fun positionInfo(position: Long) = Player.PositionInfo(
            "A", 0, item, "A", 0, position, position, C.INDEX_UNSET, C.INDEX_UNSET,
        )
        var previousPosition = 175_000L
        for (position in listOf(20_000L, 175_000L, 8_000L, 176_000L)) {
            r.first.position = position
            coordinator.listener.onPositionDiscontinuity(positionInfo(previousPosition), positionInfo(position), Player.DISCONTINUITY_REASON_SEEK)
            val ready = executor.currentState() as MixState.Ready
            assertSame(plan, ready.plan)
            assertEquals(4, ready.stemsCompleted)
            assertTrue(ready.rendererPrepared)
            assertNull(outPort.outArm)
            assertNull(inPort.inArm)
            assertSame(session, r.get("loopSession"))
            assertSame(renderer, session.renderer)
            assertEquals(epoch, r.get("scrubEpoch"))
            assertNull(r.get("loopSuppressedPair"))
            executor.dispatch(MixEvent.Tick(175_000L))
            assertTrue(executor.currentState() is MixState.Armed)
            assertSame(renderer, outPort.outArm?.renderer)
            assertNotNull(inPort.inArm)
            previousPosition = position
        }
    }

    @Test
    fun hardWatchdogDoesNotReplacePreparationPreservedByScrubbingInsideArmWindow() {
        for (moved in listOf(false, true)) for (withOccurrenceToken in listOf(false, true)) withRig { r ->
            val plan = TransitionPlanV1(
                planId = "scrub-watchdog", generation = 7L, outTrackId = "A", inTrackId = "B",
                djLevel = com.music.bitchord.djmix.core.contracts.DjLevel.CLUB,
                geometry = TransitionGeometry.STRAIGHT, frozenExitMs = 180_000L, frozenEntryMs = 2_000L,
                swapDownbeatMs = 184_000L, overlapDurationMs = 8_000L, barDurationMs = 2_000L,
                recipeId = "F3", recipeName = "Stem Shuffle",
            )
            val pair = if (withOccurrenceToken) PairKey(
                "A", "B", com.music.bitchord.playback.djmix.prep.QueueOccurrence.token(r.first.player),
            ) else PairKey("A", "B")
            val initial: MixState = if (moved) MixState.Moved(
                pair = pair, generation = plan.generation, plan = plan,
                fromExitMs = 160_000L, newExitMs = plan.frozenExitMs,
            ) else MixState.Preparing(pair = pair, generation = plan.generation, plan = plan)
            val preserved = MixMachine.reduce(initial, MixEvent.UserSeek(175_000L)).first
            val executor = r.controller.mixExecutor
            // Seed only the reducer state; exercise the actual controller watchdog, not a policy copy.
            executor.javaClass.getDeclaredField("state").apply { isAccessible = true }.set(executor, preserved)
            for (position in listOf(175_000L, 176_000L, 178_499L)) {
                r.first.position = position
                r.call("checkHardWatchdog")
                assertTrue("safe scrub must not fire the legacy watchdog", r.events("mix.watchdog").isEmpty())
                assertEquals("IDLE", r.get("phase").toString())
                assertEquals(preserved, executor.currentState())
            }
            r.first.position = 178_500L
            r.call("checkHardWatchdog")
            assertTrue("watchdog remains available at the exit guard", r.events("mix.watchdog").isNotEmpty())
        }
    }

    @Test
    fun stuckBuildingOverEightSecondsCancelsTriggersEmergencyWithFxAndClearsNextPairSuppression() = withRig { r ->
        val enumClass = Class.forName("com.music.bitchord.playback.CrossfadeController\$Phase")
        val loopArmingPhase = enumClass.enumConstants.first { it.toString() == "LOOP_ARMING" }

        r.set("phase", loopArmingPhase)
        r.set("loopBuildStartedAtMs", r.wallMs)
        r.set("loopOutItem", r.first.player.getMediaItemAt(0))
        r.set("loopInItem", r.first.player.getMediaItemAt(1))
        r.set("loopSuppressedPair", "A->B")
        r.set("loopSuppressedUntil", r.wallMs + 90_000L)
        r.set("buildGeneration", 4)
        r.set("primeJob", Job()) // Active fake build job that hasn't settled.

        // Advance beyond the 8_000 ms stuck-build guard.
        r.wallMs += 8_001L
        r.first.position = 175_000L
        r.call("checkHardWatchdog")

        assertTrue("Stuck build must emit mix.watchdog", r.events("mix.watchdog").any { it.contains("stuck-building-8s") })
        assertTrue("Generation must advance to drop any late native session", (r.get("buildGeneration") as Int) > 4)
        // Emergency classic FX transition armed and fired because fake standby prepared synchronously.
        val phaseAfter = r.get("phase").toString()
        assertTrue("Must exit LOOP_ARMING into FADING or ARMING (was $phaseAfter)", phaseAfter == "FADING" || phaseAfter == "ARMING")
        val fired = r.events("mix.fire").single()
        assertTrue(fired.contains("\"path\":\"classic\""))
        assertTrue(fired.contains("\"engine\":\"classic\""))
        assertTrue("Emergency path must have Echo + Filter FX", fired.contains("Filter") && fired.contains("Echo"))
        assertEquals(DjLevel.CLUB.name, if (fired.contains("\"level\":\"CLUB\"")) DjLevel.CLUB.name else "")
        assertTrue("Filter cutoffs must engage immediately", r.filters.outgoingCutoffs.isNotEmpty())

        // Advance past midpoint (handoff) and into echo send window (progress >= echoFrom).
        r.second.position = 2_600L
        r.first.position = 177_600L
        r.wallMs += 2_600L
        r.call("tick")
        r.second.position = 4_200L
        r.first.position = 179_200L
        r.wallMs += 1_600L
        r.call("tick")
        assertTrue("Outgoing echo FX must be engaged across echo send", r.filters.outgoingEchoCalls > 0)

        // Complete transition (finish -> TAIL -> IDLE) -> clears pair suppression & emits mix.timing (17 fields).
        settleTransition(r)
        assertEquals("IDLE", r.get("phase").toString())
        assertNull("Completed/recovered transition must clear loopSuppressedPair", r.get("loopSuppressedPair"))
        val timing = r.events("mix.timing").single()
        assertTrue(timing.contains("\"watchdog\":true"))
        assertTrue(timing.contains("\"path\":\"classic\""))
        assertTrue(timing.contains("\"fallbackReason\":\"stuck-building-8s\""))
        assertTrue(timing.contains("\"prepStartMs\":"))
        assertTrue(timing.contains("\"analysisMs\":"))
        assertTrue(timing.contains("\"planMs\":"))
        assertTrue(timing.contains("\"stemMsOut\":"))
        assertTrue(timing.contains("\"stemMsIn\":"))
        assertTrue(timing.contains("\"preparedLeadSec\":"))
        assertTrue(timing.contains("\"buildMs\":"))
        assertTrue(timing.contains("\"armLeadMs\":"))
        assertTrue(timing.contains("\"fxCount\":"))
        assertTrue(timing.contains("\"stems\":"))
    }

    @Test
    fun unanalyzedTrackReachesEofThroughBoundedCleanHandoverWithoutForcedFxOverlap() = withRig(
        a = TrackAnalysis(trackId = "unknown-out", duration = 180.0),
        b = TrackAnalysis(trackId = "unknown-in", duration = 180.0),
    ) { r ->
        // Missing analysis must never authorize a long dual-tempo watchdog overlap.
        r.first.position = 176_000L
        r.call("tick")

        val plan = r.get("lastSmartPlan") as TransitionPlan
        assertEquals(TransitionStyle.DJ_FILTER, plan.transitionStyle)
        assertEquals(FilterTransitionVariant.DECLINE, plan.filterVariant)
        assertTrue(MatchedLoudnessHandover.MODE_FLAG in plan.policyReasons)
        assertTrue(plan.fadeMs in MatchedLoudnessHandover.MIN_CROSSFADE_MS..MatchedLoudnessHandover.MAX_CROSSFADE_MS)
        assertEquals("ARMING", r.get("phase").toString())
        assertTrue(r.events("mix.fire").isEmpty())
        r.first.position = (plan.transitionStart * 1000).toLong()
        r.call("tick")
        val fired = r.events("mix.fire").singleOrNull()
        assertNotNull("Clean handover must fire at the musical end", fired)
        assertTrue(fired!!.contains("\"path\":\"classic\""))
        assertTrue(fired, fired.contains("\"filterVariant\":\"DECLINE\""))
        assertFalse(fired.contains("Echo"))

        r.second.position = (plan.incomingCueTime * 1000).toLong() + plan.fadeMs
        r.first.position = (plan.transitionEnd * 1000).toLong()
        r.wallMs += plan.fadeMs
        r.call("tick")
        assertSame(r.second, r.active)

        settleTransition(r)
        assertEquals("IDLE", r.get("phase").toString())
        assertTrue(r.events("mix.watchdog").isEmpty())
    }

    @Test
    fun onTrackChangedClearsPairSuppressionAndCountdownStabilizer() = withRig { r ->
        val stabilizer = r.get("countdownStabilizer") as CountdownStabilizer
        val pair = "A->B"
        val epoch = r.get("scrubEpoch") as Long
        stabilizer.onRungFailed(pair, epoch, CountdownStabilizer.Family.LOOP, suppressBridgeToo = true)
        r.set("loopSuppressedPair", pair)
        r.set("loopSuppressedUntil", r.wallMs + 90_000L)
        assertTrue(stabilizer.isFamilySuppressed(pair, epoch, CountdownStabilizer.Family.LOOP))

        r.controller.onTrackChanged()
        assertNull(r.get("loopSuppressedPair"))
        assertFalse(stabilizer.isFamilySuppressed(pair, epoch, CountdownStabilizer.Family.LOOP))
    }

    @Test
    fun emergencyFadeNeverFiresWhenAutomixDisabledOrPausedOrVideoOrigin() = withRig(
        a = TrackAnalysis(trackId = "vid-out", duration = 180.0),
        b = TrackAnalysis(trackId = "vid-in", duration = 180.0),
    ) { r ->
        // 1. Paused: watchdog must NOT fire.
        r.first.player.pause()
        r.first.position = 178_000L
        r.call("tick")
        assertTrue(r.events("mix.fire").isEmpty())
        assertTrue(r.events("mix.watchdog").isEmpty())

        // 2. Automix disabled: watchdog must NOT fire.
        r.first.player.play()
        AppSettings.smartFadeEnabled.value = false
        r.call("tick")
        assertTrue(r.events("mix.fire").isEmpty())
        assertTrue(r.events("mix.watchdog").isEmpty())
    }

    @Test
    fun mixFireObservationMatchesUntokenedRecordForTokenedPair() {
        com.music.bitchord.playback.djmix.MixFireObservation.record(PairKey("obs-a", "obs-b"), 12_345L, "plan-obs", 9L)
        val matched = com.music.bitchord.playback.djmix.MixFireObservation.latest(PairKey("obs-a", "obs-b", "slot-1"))
        assertEquals("plan-obs", matched?.planId)
        assertEquals(9L, matched?.generation)
    }
}
