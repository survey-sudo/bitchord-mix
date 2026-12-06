package com.music.bitchord.playback.djmix

import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.playback.CrossfadeController
import com.music.bitchord.playback.loopmix.GridSource
import com.music.bitchord.playback.loopmix.LoopMixPort
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.LoopMix
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import kotlin.math.roundToLong

class LoopMixDriverTest {
    @Test
    fun handoverRecoversRealPlayerLagAndLeavesAlignmentUnmeasured() {
        Rig().use { rig ->
            val m = rig.session.handoverMixSec + .4
            val targetSec = rig.session.handoverTrack + .4
            rig.incoming.positionMs = (targetSec * 1000).roundToLong() - 875L
            rig.incoming.seekOffsetMs = 12L
            rig.finish(m, targetSec - 1.024)

            assertEquals(listOf((targetSec * 1000).roundToLong()), rig.incoming.seeks)
            // P1 #3: post-seek player sits on the target by construction; without a
            // fresh sink timestamp, alignment stays unmeasured (NaN), not near-zero.
            assertTrue(rig.session.alignedErrorMs.isNaN())
            assertEquals(listOf("loop-handover-drift-recovery"), rig.completions)
            assertNull(rig.controller.loopState.loopSession)
        }
    }

    @Test
    fun handoverIgnoresStaleSinkTimestampWhenPlayerHasAlreadyCaughtUp() {
        Rig().use { rig ->
            val m = rig.session.handoverMixSec + .4
            val targetSec = rig.session.handoverTrack + .4
            rig.incoming.positionMs = (targetSec * 1000).roundToLong() + 32L
            rig.finish(m, targetSec - 1.024)

            assertTrue(rig.incoming.seeks.isEmpty())
            assertEquals(32.0, rig.session.alignedErrorMs, 1.0)
            assertEquals(listOf("loop-complete"), rig.completions)
            assertNull(rig.controller.loopState.loopSession)
        }
    }

    @Test
    fun handoverNeverSeeksAPlayerTheListenerAlreadyHears() {
        // Both clocks agree that the incoming player is 300 ms behind (then 400 ms ahead of)
        // the deck, but it is past its handover point, so its sink has already faded it in:
        // a corrective seek would be a jump in audible music. The residual is accepted and
        // recorded, never repositioned.
        listOf(-300L, 400L).forEach { offsetMs ->
            Rig().use { rig ->
                val m = rig.session.handoverMixSec + .4
                val targetSec = rig.session.handoverTrack + .4
                val targetMs = (targetSec * 1000).roundToLong()
                rig.incoming.positionMs = targetMs + offsetMs
                rig.finish(m, targetSec + offsetMs / 1000.0)

                assertTrue("audible player must not be repositioned (offset $offsetMs)", rig.incoming.seeks.isEmpty())
                assertEquals(listOf("loop-complete"), rig.completions)
                assertEquals(offsetMs.toDouble(), rig.session.alignedErrorMs, 1.0)
                assertNull(rig.controller.loopState.loopSession)
            }
        }
    }

    @Test
    fun handoverKeepsTheMeasuredResidualWhenBothClocksAreAligned() {
        Rig().use { rig ->
            val m = rig.session.handoverMixSec + .4
            val targetSec = rig.session.handoverTrack + .4
            rig.incoming.positionMs = (targetSec * 1000).roundToLong() + 60L
            rig.finish(m, targetSec + .018)

            assertTrue(rig.incoming.seeks.isEmpty())
            assertEquals(18.0, rig.session.alignedErrorMs, .1)
        }
    }

    @Test
    fun inPortInterruptBetweenSwapAndReleaseDoesNotBailAudibleNativeMix() {
        Rig().use { rig ->
            val previousAlignment = Job()
            rig.controller.loopState.loopAlignJob = previousAlignment
            val m = rig.session.clock.adoptionAt + 0.2
            assertTrue(m < rig.session.clock.releaseAt)
            rig.drive(m, interrupted = true)

            assertSame(rig.session, rig.controller.loopState.loopSession)
            assertTrue(rig.completions.isEmpty())
            assertTrue(rig.outPort.tookOver)
            assertFalse(rig.inPort.interrupted)
            assertTrue(previousAlignment.isCancelled)
            val restarted = requireNotNull(rig.controller.loopState.loopAlignJob)
            assertNotSame(previousAlignment, restarted)
            assertTrue(restarted.isActive)
        }
    }

    @Test
    fun postReleaseInterruptAllowsRecoveryAndBailsAfter250MsOfBuffering() {
        Rig().use { rig ->
            val m = rig.session.clock.releaseAt + 0.1
            rig.incoming.state = Player.STATE_BUFFERING
            rig.drive(m, interrupted = true)

            rig.nowMs += 249L
            rig.drive(m)
            assertSame(rig.session, rig.controller.loopState.loopSession)

            rig.incoming.state = Player.STATE_READY
            rig.drive(m)
            assertFalse(rig.inPort.interrupted)
            assertSame(rig.session, rig.controller.loopState.loopSession)

            rig.incoming.state = Player.STATE_BUFFERING
            rig.nowMs += 1L
            rig.drive(m, interrupted = true)
            assertSame(rig.session, rig.controller.loopState.loopSession)
            rig.nowMs += 249L
            rig.drive(m)
            assertSame(rig.session, rig.controller.loopState.loopSession)

            rig.nowMs += 1L
            rig.drive(m)
            assertNull(rig.controller.loopState.loopSession)
            assertEquals(listOf("a sink was flushed"), rig.completions)
        }
    }

    @Test
    fun audioBecomingNoisyDispatchesUserPauseAndPausesLoopMixWithoutBailing() {
        Rig(handedOff = false).use { rig ->
            rig.controller.listenTo(rig.outgoing.player)
            val prep = rig.prepCoordinator()
            prep.listener.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)

            assertTrue(rig.controller.mixExecutor.currentState().userPaused)
            rig.outgoing.playWhenReady = false
            rig.drive(rig.session.clock.adoptionAt - 0.5)

            assertSame(rig.session, rig.controller.loopState.loopSession)
            assertTrue(rig.completions.isEmpty())
            assertFalse(rig.outgoing.playWhenReady)
            assertFalse(rig.incoming.playWhenReady)
        }
    }

    @Test
    fun transientSuppressionMirrorsOntoShadowDeckWithoutPausingFocusHolder() {
        Rig(handedOff = false).use { rig ->
            val m = rig.session.clock.adoptionAt - 0.5
            rig.outgoing.playWhenReady = true
            rig.incoming.playWhenReady = true
            rig.outgoing.suppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
            rig.drive(m)

            assertTrue(rig.outgoing.playWhenReady)
            assertFalse(rig.incoming.playWhenReady)
            assertSame(rig.session, rig.controller.loopState.loopSession)
            assertTrue(rig.completions.isEmpty())

            rig.outgoing.suppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
            rig.drive(m)
            assertTrue(rig.incoming.playWhenReady)
        }
    }

    private class Rig(handedOff: Boolean = true) : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        val outgoing = Deck()
        val incoming = Deck()
        val outPort = LoopMixPort()
        val inPort = LoopMixPort()
        val completions = mutableListOf<String?>()
        var nowMs = 10_000L
        private val pick = LoopMix.Pick(100.0, 108.0, 4, 0.5, 120.0, 0.0, LoopMix.Check.MASK)
        val session = testPreparedLoopSession(
            LoopMix.Plan(pick, pick.copy(loopStart = 12.0, loopEnd = 20.0), 1.0, 4, 4, 4, 12,
                adoptionAtOverrideSec = 20.0),
            "out", "in", 48_000,
        )
        val controller = CrossfadeController(
            scope, { incoming.player }, { outgoing.player }, { _, _ -> error("Already handed off") },
            onBlendHeadroom = { completions.add(completeReason()) },
            nowMs = { nowMs },
        )

        init {
            session.attach(outPort, inPort)
            inPort.armIncoming(LoopMixPort.InArm(12_000_000L))
            outPort.tookOver = true
            controller.loopState.loopSession = session
            controller.loopState.loopIncomingStarted = true
            controller.loopState.lastLoopAnnounceAt = nowMs
            field("outgoing").set(controller, outgoing.player)
            field("incoming").set(controller, incoming.player)
            field("handedOff").setBoolean(controller, handedOff)
            val phase = field("phase")
            phase.set(controller, requireNotNull(phase.type.enumConstants).first { it.toString() == "LOOP_RUNNING" })
        }

        fun prepCoordinator(): PrepCoordinator =
            (field("prepCoordinator\$delegate").get(controller) as Lazy<*>).value as PrepCoordinator

        private fun field(name: String) = CrossfadeController::class.java.getDeclaredField(name).apply { isAccessible = true }

        private fun completeReason(): String? = field("lastCompleteReason").get(controller) as String?

        fun finish(m: Double, incomingSec: Double) {
            val nowNanos = System.nanoTime()
            outPort.publishPosition(((session.plan.out.loopStart + m) * 1_000_000).roundToLong(),
                nowNanos, outPort.generation, outPort.clockEpoch)
            inPort.publishPosition((incomingSec * 1_000_000).roundToLong(), nowNanos, inPort.generation, inPort.clockEpoch)
            controller.loopMixDriver.finishLoop()
        }

        fun drive(m: Double, interrupted: Boolean = inPort.interrupted) {
            inPort.interrupted = interrupted
            val outPositionUs = ((session.plan.out.loopStart + m) * 1_000_000).roundToLong()
            outPort.publishPosition(outPositionUs, System.nanoTime(), outPort.generation, outPort.clockEpoch)
            controller.loopMixDriver.driveLoopMix()
        }

        override fun close() {
            controller.release()
            scope.cancel()
            session.close()
        }
    }

    private class Deck {
        var state = Player.STATE_READY
        var positionMs = 0L
        var seekOffsetMs = 0L
        var playWhenReady = true
        var suppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        val seeks = mutableListOf<Long>()
        val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
            when (method.name) {
                "getPlaybackState" -> state
                "getPlaybackParameters" -> PlaybackParameters.DEFAULT
                "getPlayWhenReady" -> playWhenReady
                "setPlayWhenReady" -> { playWhenReady = args!![0] as Boolean; null }
                "getPlaybackSuppressionReason" -> suppressionReason
                "isPlaying" -> state == Player.STATE_READY && playWhenReady && suppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
                "getCurrentPosition" -> positionMs
                "seekTo" -> {
                    val targetMs = args!![args.lastIndex] as Long
                    seeks += targetMs
                    positionMs = targetMs + seekOffsetMs
                    null
                }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as ExoPlayer
    }
}

/** Supplies a session identity and a renderer readout without native JNI. */
internal fun testPreparedLoopSession(
    plan: LoopMix.Plan,
    outId: String,
    inId: String,
    sampleRate: Int,
    generation: Long = 0L,
    planId: String = "",
    latencyFrames: Int = 0,
    canonicalScript: com.music.bitchord.djmix.core.contracts.TransitionScriptV1? = null,
    canonicalNoStemVariant: Boolean = false,
): LoopMixSession {
    val clock = LoopMix.Clock(plan)
    val renderer = LoopMixRenderer(sampleRate, object : LoopMixRenderer.Readout {
        override fun firstFrame() = 0L
        override fun heard(index: Int) = 0.0
        override fun exitGateViolations() = 0
        override fun limiterLatencyFrames() = latencyFrames
    })
    val constructor = LoopMixSession::class.java.declaredConstructors.single { it.parameterCount == 18 }
    constructor.isAccessible = true
    return constructor.newInstance(
        plan, clock, outId, inId, renderer, sampleRate, clock.elementTrackTime, null, null,
        GridSource.UNKNOWN, GridSource.UNKNOWN, "v2-native",
        generation, planId, canonicalScript, canonicalScript?.renderGeometry, canonicalNoStemVariant, 1f,
    ) as LoopMixSession
}
