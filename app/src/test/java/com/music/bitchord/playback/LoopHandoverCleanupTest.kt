package com.music.bitchord.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import com.music.bitchord.playback.audio.DspChain
import com.music.bitchord.playback.audio.PrecisionAudioSink
import com.music.bitchord.playback.audio.PrecisionAudioSinkTest
import com.music.bitchord.playback.loopmix.LoopMixPort
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.LoopMix
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.roundToLong

/** Exercises production finishLoop (and finish routing), not a copied decision helper. */
@androidx.annotation.OptIn(UnstableApi::class)
class LoopHandoverCleanupTest {
    private class Deck(val name: String, val events: MutableList<String>) {
        var position = 0L
        var ready = true
        var playing = true
        var state = Player.STATE_READY // Media3 READY is 3, not ENDED (4).
        var volume = 1f
        val seeks = mutableListOf<Long>()
        val destructive = mutableListOf<String>()
        var onMute: (() -> Unit)? = null
        var onStop: (() -> Unit)? = null
        var onIsPlaying: (() -> Unit)? = null
        var onSeek: (() -> Unit)? = null
        val listeners = mutableListOf<Player.Listener>()
        var discontinuities = 0
        val items = mutableListOf(
            MediaItem.Builder().setMediaId("out").build(),
            MediaItem.Builder().setMediaId("in").build(),
        )
        val player: ExoPlayer = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "getCurrentMediaItem" -> items.firstOrNull()
                "getCurrentMediaItemIndex", "getCurrentPeriodIndex" -> 0
                "getMediaItemCount" -> items.size
                "getMediaItemAt" -> items[args!![0] as Int]
                "getNextMediaItemIndex" -> if (items.size > 1) 1 else -1
                "getCurrentTimeline" -> Timeline.EMPTY
                "getPlaybackState" -> state
                "getPlaybackParameters" -> PlaybackParameters.DEFAULT
                "getPlayWhenReady" -> ready
                "setPlayWhenReady" -> { ready = args!![0] as Boolean; events.add("$name:play=$ready"); null }
                "isPlaying" -> { onIsPlaying?.invoke(); playing && ready && state == Player.STATE_READY }
                "getCurrentPosition" -> position
                "addListener" -> { listeners.add(args!![0] as Player.Listener); null }
                "removeListener" -> { listeners.remove(args!![0] as Player.Listener); null }
                "seekTo" -> {
                    val before = Player.PositionInfo(null, 0, null, null, 0, position, position, -1, -1)
                    position = args!!.last() as Long
                    seeks.add(position)
                    events.add("$name:seek")
                    onSeek?.invoke()
                    val after = Player.PositionInfo(null, 0, null, null, 0, position, position, -1, -1)
                    listeners.toList().forEach {
                        discontinuities++
                        it.onPositionDiscontinuity(before, after, Player.DISCONTINUITY_REASON_SEEK)
                    }
                    null
                }
                "getVolume" -> volume
                "setVolume" -> { volume = args!![0] as Float; if (volume == 0f) onMute?.invoke(); null }
                "stop", "clearMediaItems", "release" -> {
                    destructive.add(method.name)
                    if (method.name == "stop") onStop?.invoke()
                    null
                }
                "getDuration" -> 200_000L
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

    private class Rig(
        delaySec: Double = 0.3,
        anchor: Double = 13.0,
        started: Boolean = true,
        adopted: Boolean = true,
        incomingAudio: IncomingPcm? = null,
    ) : AutoCloseable {
        val events = mutableListOf<String>()
        val out = Deck("out", events)
        val inn = Deck("in", events)
        val outPort = LoopMixPort()
        val inPort = incomingAudio?.sink?.dspChain?.transition?.loop ?: LoopMixPort()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        private var clockPublishedAt = 0L
        private val targetAtPublish = anchor + delaySec
        private var invocationStart = 0L
        private var invocationEnd = 0L
        var completionReason: Any? = null
        var completionInitiatingExitReason: Any? = null
        var completionAcceptanceStatus: Any? = null
        var completionTookOver: Any? = null
        var nowMs = 10_000L
        // 12 beats including settle at 1/6 s gives elementAt=2 s, matching
        // the native freeze reproduction's cleanup at mix 2.3 / track 13.3.
        private val pick = LoopMix.Pick(100.0, 100.0 + 4.0 / 6, 1, 1.0 / 6, 360.0, 0.0, LoopMix.Check.MASK)
        private val plan = LoopMix.Plan(pick, pick.copy(loopStart = 11.0, loopEnd = 11.0 + 4.0 / 6), 1.0, 0, 1, 0, 1)
        val clock = LoopMix.Clock(plan)
        private val renderer = LoopMixRenderer(48_000, object : LoopMixRenderer.Readout {
            override fun firstFrame() = -48_000L
            override fun heard(index: Int) = 13.032 // frozen last-generated endpoint
            override fun exitGateViolations() = 0
        })
        val session = LoopMixSession::class.java.getDeclaredConstructor(
            LoopMix.Plan::class.java, LoopMix.Clock::class.java, String::class.java, String::class.java,
            LoopMixRenderer::class.java, Int::class.javaPrimitiveType, Double::class.javaPrimitiveType,
        ).apply { isAccessible = true }.newInstance(plan, clock, "out", "in", renderer, 48_000, anchor)
        val controller = CrossfadeController(
            scope, { if (adopted) inn.player else out.player }, { out.player }, { _, _ -> events.add("adopt") },
            onBlendHeadroom = {
                completionReason = get("lastCompleteReason")
                completionInitiatingExitReason = get("initiatingExitReason")
                completionAcceptanceStatus = get("capturedTakeoverSpliceBufferStatus")
                completionTookOver = get("capturedLoopTookOver")
            },
            nowMs = { nowMs },
            loopPortOf = { player -> when (player) { inn.player -> inPort; out.player -> outPort; else -> null } },
        )

        init {
            session.attach(outPort, inPort)
            session.armIncoming(inPort, outgoingNormalization = 0.5f, incomingNormalization = 1f)
            outPort.tookOver = true
            out.position = ((100.0 + clock.elementAt + delaySec) * 1000).roundToLong()
            inn.position = ((anchor + delaySec) * 1000).roundToLong()
            set("loopSession", session)
            set("outgoing", out.player)
            set("incoming", inn.player)
            set("loopIncomingStarted", started)
            set("handedOff", adopted)
            val phase = field("phase").type.enumConstants.first { it.toString() == "LOOP_RUNNING" }
            set("phase", phase)
            val now = System.nanoTime()
            clockPublishedAt = now
            outPort.publishPosition(out.position * 1000, now, outPort.generation, outPort.clockEpoch)
            inPort.publishPosition(inn.position * 1000, now, inPort.generation, inPort.clockEpoch)
        }

        // vc103 One-Brain cutover: executedRoute (and other routing state) is a forwarding
        // property backed by MixEventRouter, with no backing field on CrossfadeController.
        private val eventRouter: Any by lazy {
            CrossfadeController::class.java.getDeclaredField("mixEventRouter")
                .apply { isAccessible = true }.get(controller)
        }
        private fun field(name: String): java.lang.reflect.Field =
            runCatching { CrossfadeController::class.java.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
                ?: runCatching { eventRouter.javaClass.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
                ?: error("no field '$name' on CrossfadeController or MixEventRouter")
        private fun fieldOwner(name: String): Pair<Any, java.lang.reflect.Field> {
            declaredField(CrossfadeController::class.java, name)?.let { return controller to it }
            declaredField(eventRouter.javaClass, name)?.let { return eventRouter to it }
            error("no field '$name' on CrossfadeController or MixEventRouter")
        }
        private fun declaredField(type: Class<*>, name: String) =
            runCatching { type.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
        fun set(name: String, value: Any) = fieldOwner(name).let { (owner, field) -> field.set(owner, value) }
        fun get(name: String): Any? = fieldOwner(name).let { (owner, field) -> field.get(owner) }
        fun invoke(name: String = "finishLoop") {
            invocationStart = System.nanoTime()
            CrossfadeController::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(controller)
            invocationEnd = System.nanoTime()
        }
        fun invokeLoopBail(reason: String) {
            CrossfadeController::class.java.declaredMethods.single { it.name == "loopBail" && it.parameterCount == 4 }
                .apply { isAccessible = true }.invoke(controller, reason, true, false, false)
        }
        fun invokeLoopFallback(reason: String) {
            CrossfadeController::class.java.getDeclaredMethod("loopFallBack", String::class.java)
                .apply { isAccessible = true }.invoke(controller, reason)
        }
        fun armNewLoopAttempt() {
            CrossfadeController::class.java.declaredMethods.single { it.name == "armLoop" && it.parameterCount == 6 }
                .apply { isAccessible = true }.invoke(controller, session, out.player, inn.player, 1, outPort, inPort)
        }
        fun assertRecoveryAtCurrentTarget() {
            val target = inn.seeks.single()
            val earliest = ((targetAtPublish + (invocationStart - clockPublishedAt) / 1e9) * 1000).roundToLong()
            val latest = ((targetAtPublish + (invocationEnd - clockPublishedAt) / 1e9) * 1000).roundToLong()
            assertTrue("target=$target expected=$earliest..$latest", target in earliest - 1..latest + 1)
        }
        fun incomingPosition(seconds: Double) {
            inn.position = (seconds * 1000).roundToLong()
            inPort.publishPosition((seconds * 1e6).roundToLong(), System.nanoTime(), inPort.generation, inPort.clockEpoch)
        }
        fun setIncomingPublicationInProgress(inProgress: Boolean) {
            LoopMixPort::class.java.getDeclaredField("positionSequence").apply { isAccessible = true }
                .setLong(inPort, if (inProgress) 3L else 4L)
        }
        fun registerSessionListener() {
            CrossfadeController::class.java.getDeclaredMethod("listenTo", ExoPlayer::class.java)
                .apply { isAccessible = true }.invoke(controller, inn.player)
        }
        override fun close() { scope.cancel() }
    }

    private class IncomingPcm {
        private val delegate = PrecisionAudioSinkTest.FakeAudioSink()
        val sink = PrecisionAudioSink(
            delegate, DspChain(SpatialAudioProcessor(), EqualizerProcessor(), TransitionFilterProcessor()),
            enableFloatOutput = true,
        )

        init { configure() }

        fun configure() {
            val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setPcmEncoding(C.ENCODING_PCM_FLOAT).setChannelCount(2).setSampleRate(48_000).build()
            sink.configure(AudioSink.AudioSinkConfig.Builder(format).build())
        }

        fun sample(trackUs: Long): Float {
            val input = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder())
            input.putFloat(0.4f).putFloat(0.4f).flip()
            assertTrue(sink.handleBuffer(input, trackUs, 1))
            return delegate.lastHandledBuffer!!.order(ByteOrder.nativeOrder()).getFloat(0)
        }
    }

    @Test fun lateSilentBRetainsMatchedGainAndSpliceAcrossRecoveryFlushAndCompletion() {
        for (adoptOriginal in listOf(false, true)) for (flushInsideSeek in listOf(false, true)) {
            val audio = IncomingPcm()
            Rig(incomingAudio = audio).use { r ->
                r.registerSessionListener()
                if (adoptOriginal) assertEquals(0f, audio.sample(12_750_000), 0f)
                r.incomingPosition(12.75) // Both clocks lag >150 ms, and B is still before H=13.
                if (flushInsideSeek) r.inn.onSeek = { audio.sink.flush() }
                r.invoke()
                if (!flushInsideSeek) audio.sink.flush()

                assertEquals("loop-handover-drift-recovery", r.completionReason)
                assertEquals(1, r.inn.seeks.size)
                assertNull(r.inPort.inArm) // Transport complete; the envelope still owns the samples.
                assertEquals(0.5f, requireNotNull(r.inPort.incomingHandover).handoverGain, 0f)
                assertEquals(listOf("stop"), r.out.destructive)
                assertTrue(r.inn.destructive.isEmpty())

                assertEquals(0f, audio.sample(C.TIME_UNSET), 0f)
                // No PCM arrived for another 1.8 seconds: it still starts the same 25 ms
                // splice at matched gain, rather than skipping ahead through the gain glide.
                val firstUs = (r.inn.seeks.single() + 1_800L) * 1000L
                assertEquals(0f, audio.sample(firstUs), 0f)
                assertEquals(0.1f, audio.sample(firstUs + 12_500), 1e-6f)
                assertEquals(0.2f, audio.sample(firstUs + 25_000), 1e-6f)
                assertEquals(0.3f, audio.sample(firstUs + 1_025_000), 1e-6f)
                assertEquals(0.4f, audio.sample(firstUs + 2_025_000), 1e-6f)
            }
        }
    }

    @Test fun unstartedBRetainsMatchedGainUntilItsFirstRecoveredPcm() {
        val audio = IncomingPcm()
        Rig(started = false, adopted = false, incomingAudio = audio).use { r ->
            r.inn.ready = false
            r.inn.state = Player.STATE_BUFFERING
            r.inPort.invalidatePosition()
            r.invoke()
            audio.sink.flush() // Startup and seek may each flush before the first recovered PCM.
            audio.sink.flush()
            audio.sink.reset()
            audio.configure()

            assertEquals(listOf("in:seek", "in:play=true", "adopt"), r.events)
            val firstUs = r.inn.seeks.single() * 1000L
            assertEquals(0f, audio.sample(firstUs), 0f)
            assertEquals(0.1f, audio.sample(firstUs + 12_500), 1e-6f)
            assertEquals(0.2f, audio.sample(firstUs + 25_000), 1e-6f)
        }
    }

    @Test fun alreadyAudibleBCompletesWithoutSeekOrAnotherSplice() {
        val audio = IncomingPcm()
        Rig(incomingAudio = audio).use { r ->
            assertEquals(0.2f, audio.sample(13_025_000), 1e-6f)
            r.incomingPosition(13.05) // Both clocks behind, but this B is already audible.
            r.invoke()

            assertTrue(r.inn.seeks.isEmpty())
            assertEquals("loop-complete", r.completionReason)
            r.session.close() // Native/session retirement must leave the surviving envelope alone.
            val expected = 0.4f * PrecisionAudioSink.handoverLevelAt(0.5f, 0.3 / 2.0)
            assertEquals(expected, audio.sample(13_325_000), 1e-6f)
            assertNull(r.inPort.inArm)
        }
    }

    @Test fun repeatedOccurrenceCancelsPendingRecoveryEvenAtTheSameQueueIndex() {
        val audio = IncomingPcm()
        Rig(incomingAudio = audio).use { r ->
            r.incomingPosition(12.75)
            r.invoke()
            audio.sink.flush()
            r.registerSessionListener()
            val before = Player.PositionInfo(null, 0, null, null, 0, r.inn.position, r.inn.position, -1, -1)
            val after = Player.PositionInfo(null, 0, null, null, 0, 0L, 0L, -1, -1)
            r.inn.listeners.toList().forEach {
                it.onPositionDiscontinuity(before, after, Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
            }

            assertNull(r.inPort.incomingHandover)
            assertEquals(0.4f, audio.sample(0L), 1e-6f)
        }
    }

    @Test fun userSeekCancelsPendingRecoveryEvenInsideTheScrubSuppressionWindow() {
        val audio = IncomingPcm()
        Rig(incomingAudio = audio).use { r ->
            r.incomingPosition(12.75)
            r.invoke()
            audio.sink.flush() // The authorized internal recovery seek.
            r.registerSessionListener()
            r.inn.onSeek = { audio.sink.flush() }
            r.inn.player.seekTo(0L) // A user seek, before any B PCM was decoded.

            assertNull(r.inPort.incomingHandover)
            assertEquals(0.4f, audio.sample(0L), 1e-6f)
        }
    }

    @Test fun retainedRearmUsesFreshIdentityAndKeepsTheInstalledMatchedGain() {
        Rig().use { r ->
            val previous = requireNotNull(r.inPort.inArm)
            r.inPort.disarm()
            assertTrue(r.session.rearmIncoming(r.inPort))
            val replacement = requireNotNull(r.inPort.inArm)
            assertNotSame(previous, replacement)
            assertEquals(previous.handoverUs, replacement.handoverUs)
            assertEquals(0.5f, replacement.handoverGain, 0f)
            assertFalse(r.inPort.completeIncomingHandover(previous))
        }
    }

    @Test fun staleSessionCannotRecoverOrCompleteAReplacementIncomingArm() {
        Rig().use { r ->
            val replacement = LoopMixPort.InArm(13_000_000, handoverGain = 1f)
            r.inPort.armIncoming(replacement)
            assertFalse(r.session.prepareIncomingRecovery(13_300_000))
            assertFalse(r.session.completeIncomingHandover())
            assertFalse(r.session.rearmIncoming(r.inPort))
            r.session.close()
            assertSame(replacement, r.inPort.inArm)
            assertEquals(1f, requireNotNull(r.inPort.incomingHandover).handoverGain, 0f)
        }
    }

    @Test fun alignedCleanupIgnoresFrozenGeneratedEndpointAndRetiresOnlySpare() {
        Rig().use { r ->
            var mutedArmed = false
            var retiredDisarmed = false
            r.out.onMute = { mutedArmed = mutedArmed || (r.outPort.outArm != null && r.inPort.inArm != null) }
            r.out.onStop = { retiredDisarmed = r.outPort.outArm == null && r.inPort.inArm == null }
            r.invoke()
            assertTrue(r.inn.seeks.isEmpty())
            assertTrue(r.out.seeks.isEmpty())
            assertTrue(r.inn.destructive.isEmpty())
            assertEquals(listOf("stop"), r.out.destructive)
            assertTrue(mutedArmed)
            assertTrue(retiredDisarmed)
            assertEquals("IDLE", r.get("phase").toString())
            assertEquals("loop-complete", r.completionReason)
        }
    }

    @Test fun genuineDriftRecoversToCurrentTimelineNotFrozenEndpoint() {
        Rig().use { r ->
            r.registerSessionListener()
            r.incomingPosition(12.75)
            r.inn.onSeek = { r.inPort.invalidatePosition(); r.inPort.interrupted = true }
            r.invoke()
            assertEquals(1, r.inn.seeks.size)
            assertEquals(1, r.inn.discontinuities)
            r.assertRecoveryAtCurrentTarget()
            assertEquals("loop-handover-drift-recovery", r.completionReason)
            assertTrue(r.out.seeks.isEmpty())
            assertTrue(r.inn.destructive.isEmpty())
            assertEquals("IDLE", r.get("phase").toString())
            assertNull(r.get("tailLoopSession"))
            assertEquals(listOf("stop"), r.out.destructive)
        }
    }

    @Test fun publicationContentionDefersThenCompletesOnNextLoopTickWithoutSeek() {
        Rig().use { r ->
            r.setIncomingPublicationInProgress(true)
            r.invoke()
            assertEquals("LOOP_RUNNING", r.get("phase").toString())
            assertSame(r.session, r.get("loopSession"))
            assertNotNull(r.outPort.outArm)
            assertNotNull(r.inPort.inArm)
            assertTrue(r.out.destructive.isEmpty())
            assertTrue(r.inn.seeks.isEmpty())
            r.setIncomingPublicationInProgress(false)
            r.invoke("driveLoopMix")
            assertEquals("IDLE", r.get("phase").toString())
            assertEquals("loop-complete", r.completionReason)
            assertTrue(r.inn.seeks.isEmpty())
            assertTrue(r.inn.destructive.isEmpty())
        }
    }

    @Test fun persistentPublicationContentionHasBoundedNoSeekExit() {
        Rig().use { r ->
            r.setIncomingPublicationInProgress(true)
            r.invoke()
            r.set("loopCleanupContendedSinceNanos", System.nanoTime() - 101_000_000L)
            r.invoke("driveLoopMix")
            assertEquals("TAIL", r.get("phase").toString())
            assertNull(r.get("loopSession"))
            assertEquals("loop-cleanup-clock-contention-timeout", r.get("loopRefusal"))
            assertTrue(r.inn.seeks.isEmpty())
            assertTrue(r.out.seeks.isEmpty())
            assertTrue(r.inn.destructive.isEmpty())
        }
    }

    @Test fun ordinaryMedia3PollingAgeDoesNotTurnAlignedCleanupIntoTail() {
        Rig().use { r ->
            val publishedAt = System.nanoTime() - 300_000_000L
            r.outPort.publishPosition(r.out.position * 1000 - 300_000L, publishedAt, r.outPort.generation, r.outPort.clockEpoch)
            r.inPort.publishPosition(r.inn.position * 1000 - 300_000L, publishedAt, r.inPort.generation, r.inPort.clockEpoch)
            r.invoke()
            assertEquals("IDLE", r.get("phase").toString())
            assertEquals("loop-complete", r.completionReason)
            assertTrue(r.inn.seeks.isEmpty())
            assertTrue(r.inn.destructive.isEmpty())
        }
    }

    @Test fun publicationAfterFinishReferenceKeepsAlignedIncomingOnNormalCleanup() {
        Rig().use { r ->
            var overlappingPublishedAt = 0L
            r.out.onIsPlaying = {
                // finishLoop captures its reference before querying isPlaying.
                // Publish both clocks here, after that reference but before
                // either presentedSeconds read, using the real monotonic clock.
                r.out.onIsPlaying = null
                overlappingPublishedAt = System.nanoTime()
                r.outPort.publishPosition(r.out.position * 1000, overlappingPublishedAt, r.outPort.generation, r.outPort.clockEpoch)
                r.inPort.publishPosition(r.inn.position * 1000, overlappingPublishedAt, r.inPort.generation, r.inPort.clockEpoch)
            }
            r.invoke()
            assertTrue(overlappingPublishedAt != 0L)
            assertTrue(r.inn.seeks.isEmpty())
            assertTrue(r.out.seeks.isEmpty())
            assertTrue(r.inn.destructive.isEmpty())
            assertEquals(listOf("stop"), r.out.destructive)
            assertEquals("IDLE", r.get("phase").toString())
            assertEquals("loop-complete", r.completionReason)
            assertNull(r.get("loopRefusal"))
            assertNull(r.get("tailLoopSession"))
        }
    }

    @Test fun freshClockWithinToleranceDoesNotSeekEvenIfPlayerPositionIsStale() {
        for (position in listOf(13.16, 13.3, 13.44)) {
            Rig().use { r ->
                r.incomingPosition(position)
                r.inn.position = 0L // coarse/control-thread position is not the decision clock
                r.invoke()
                assertTrue("presented=$position", r.inn.seeks.isEmpty())
                assertTrue(r.inn.destructive.isEmpty())
                assertEquals("loop-complete", r.completionReason)
            }
        }
    }

    @Test fun delayedCleanupAndActualKnotAnchorDoNotCreateDrift() {
        for (delay in listOf(0.3, 0.6, 1.0)) {
            Rig(delaySec = delay, anchor = 14.125).use { r ->
                assertNotEquals(14.125, r.clock.handoverTrackSec, 0.001)
                r.invoke()
                assertTrue("delay=$delay", r.inn.seeks.isEmpty())
                assertEquals("loop-complete", r.completionReason)
            }
        }
    }

    @Test fun unstartedBufferingIncomingIsPositionedBeforeAuthorizedPlayAndAdopt() {
        Rig(started = false, adopted = false).use { r ->
            r.inn.ready = false
            r.inn.state = Player.STATE_BUFFERING
            r.inn.position = 0L
            r.inPort.invalidatePosition()
            r.invoke()
            assertEquals(1, r.inn.seeks.size)
            r.assertRecoveryAtCurrentTarget()
            assertEquals(listOf("in:seek", "in:play=true", "adopt"), r.events)
            assertTrue(r.out.seeks.isEmpty())
            assertTrue(r.inn.destructive.isEmpty())
            assertEquals("loop-handover-unstarted-recovery", r.completionReason)
        }
    }

    @Test fun userPauseCannotStartOrAdoptUnstartedIncoming() {
        Rig(started = false, adopted = false).use { r ->
            r.out.ready = false
            r.inn.ready = false
            r.set("lastPlayWhenReadyChangeReason", Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            r.invoke()
            assertFalse(r.out.ready)
            assertFalse(r.inn.ready)
            assertFalse(r.events.contains("adopt"))
            assertTrue(r.out.seeks.isEmpty())
            assertTrue(r.inn.seeks.isEmpty())
            assertTrue(r.out.destructive.isEmpty())
        }
    }

    @Test fun startedBufferingSuppressedOrMissingClockPreservesSurvivorWithoutSeek() {
        for (failure in listOf("buffering", "suppressed", "missing", "stale", "old-arm", "flush")) {
            Rig().use { r ->
                when (failure) {
                    "buffering" -> r.inn.state = Player.STATE_BUFFERING
                    "suppressed" -> r.inn.playing = false
                    "missing", "flush" -> r.inPort.invalidatePosition()
                    "stale" -> r.inPort.publishPosition(1_000_000, System.nanoTime() - 1_000_000_000, r.inPort.generation, r.inPort.clockEpoch)
                    "old-arm" -> {
                        val generation = r.inPort.generation
                        val epoch = r.inPort.clockEpoch
                        r.inPort.armIncoming(LoopMixPort.InArm(13_000_000))
                        r.inPort.publishPosition(1_000_000, System.nanoTime(), generation, epoch)
                    }
                }
                r.invoke()
                assertTrue(failure, r.inn.seeks.isEmpty())
                assertTrue(failure, r.out.seeks.isEmpty())
                assertTrue(failure, r.inn.destructive.isEmpty())
                assertNull(r.get("loopSession"))
                assertEquals("TAIL", r.get("phase").toString())
            }
        }
    }

    @Test fun earlyFinishRoutingUsesBoundedAbnormalTailWithoutRecursionOrSeek() {
        Rig(delaySec = -0.5).use { r ->
            r.invoke("finish") // real finish -> finishLoop routing
            assertNull(r.get("loopSession"))
            assertEquals("TAIL", r.get("phase").toString())
            assertEquals("loop-cleanup-before-splice", r.get("loopRefusal"))
            assertTrue(r.inn.seeks.isEmpty())
            assertTrue(r.out.seeks.isEmpty())
            assertTrue(r.inn.destructive.isEmpty())
        }
    }

    @Test fun pausedLoopBailCauseSurvivesGuardTailAndUnknownDelegateAcceptance() {
        val dir = Files.createTempDirectory("loop-handover-cause-").toFile()
        val telemetryDir = AutomixTelemetry::class.java.getDeclaredField("dir").apply { isAccessible = true }
        val previousDir = telemetryDir.get(AutomixTelemetry)
        try {
            telemetryDir.set(AutomixTelemetry, dir)
            Rig().use { r ->
                r.set("executedRoute", mapOf("technique" to "native-bridge"))
                r.invokeLoopBail("paused")
                assertEquals("TAIL", r.get("phase").toString())
                r.nowMs += 400L
                r.invoke("driveTail")

                assertEquals("IDLE", r.get("phase").toString())
                assertEquals("paused", r.completionInitiatingExitReason)
                assertNull(r.completionAcceptanceStatus)
                assertEquals(true, r.completionTookOver)
                assertEquals("emergency-retire-guard", r.completionReason)

                val lines = File(dir, "automix-telemetry.jsonl").readLines()
                val guard = lines.single { it.contains("\"ev\":\"mix.exit.guard\"") }
                val complete = lines.single { it.contains("\"ev\":\"mix.complete\"") }
                for (line in listOf(guard, complete)) {
                    assertTrue(line, line.contains("\"initiatingExitReason\":\"paused\""))
                    assertTrue(line, line.contains("\"takeoverSpliceBufferDelegateStatus\":null"))
                    assertTrue(line, line.contains("\"tookOver\":true"))
                    assertTrue(line, line.contains("\"handedOff\":true"))
                    assertTrue(line, line.contains("\"technique\":\"native-bridge\""))
                }
                assertTrue(complete, complete.contains("\"reason\":\"emergency-retire-guard\""))
            }
            File(dir, "automix-telemetry.jsonl").writeText("")
            Rig().use { r ->
                r.outPort.publishTakeoverSpliceBufferStatus(
                    r.outPort.generation, LoopMixPort.TakeoverSpliceBufferStatus.UNRESOLVED,
                )
                r.invokeLoopFallback("paused")
                assertEquals("TAIL", r.get("phase").toString())
                assertEquals("paused", r.get("initiatingExitReason"))
                assertEquals(LoopMixPort.TakeoverSpliceBufferStatus.UNRESOLVED,
                    r.get("capturedTakeoverSpliceBufferStatus"))
                r.nowMs += 400L
                r.invoke("driveTail")
                val lines = File(dir, "automix-telemetry.jsonl").readLines()
                val guard = lines.single { it.contains("\"ev\":\"mix.exit.guard\"") }
                val complete = lines.single { it.contains("\"ev\":\"mix.complete\"") }
                for (line in listOf(guard, complete)) {
                    assertTrue(line, line.contains("\"initiatingExitReason\":\"paused\""))
                    assertTrue(line, line.contains("\"takeoverSpliceBufferDelegateStatus\":\"UNRESOLVED\""))
                    assertTrue(line, line.contains("\"tookOver\":true"))
                }
                assertTrue(complete, complete.contains("\"stage\":\"fallback\""))
                assertTrue(complete, complete.contains("\"terminal\":false"))
                assertEquals("paused", r.get("initiatingExitReason"))
                assertNull(r.get("capturedTakeoverSpliceBufferStatus"))
                assertNull(r.get("capturedLoopTookOver"))
            }
        } finally {
            telemetryDir.set(AutomixTelemetry, previousDir)
            dir.deleteRecursively()
        }
    }

    @Test fun newNativeArmClearsAttemptEvidenceButNotOpportunityOwnedContext() {
        Rig().use { r ->
            r.set("initiatingExitReason", "previous-attempt")
            r.set("capturedTakeoverSpliceBufferStatus", LoopMixPort.TakeoverSpliceBufferStatus.UNRESOLVED)
            r.set("capturedLoopTookOver", true)
            r.armNewLoopAttempt()
            assertNull(r.get("initiatingExitReason"))
            assertNull(r.get("capturedTakeoverSpliceBufferStatus"))
            assertNull(r.get("capturedLoopTookOver"))
            assertNull(r.outPort.takeoverSpliceBufferStatus)
            r.controller.release()
        }
    }
}
