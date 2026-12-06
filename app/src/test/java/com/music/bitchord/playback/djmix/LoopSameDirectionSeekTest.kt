package com.music.bitchord.playback.djmix

import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.music.bitchord.playback.CrossfadeController
import com.music.bitchord.playback.loopmix.LoopMixPort
import com.music.bitchord.playback.loopmix.LoopMixSession
import com.music.bitchord.playback.smart.LoopMix
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import kotlin.math.roundToLong

/**
 * P1 #3: recovery seeks require both clocks to agree in the same direction
 * (>150 ms, same sign). Opposite signs (+500 vs -500) must not seek, and no
 * seek path may record a fabricated near-zero alignment.
 */
class LoopSameDirectionSeekTest {

    @Test
    fun oppositeSignClocksDoNotSeek() {
        Rig().use { rig ->
            val m = rig.session.handoverMixSec + .4
            val targetSec = rig.session.handoverTrack + .4
            val targetMs = (targetSec * 1000).roundToLong()
            // Sink 500 ms behind target (drift +500); Exo 500 ms ahead (drift -500).
            rig.incoming.positionMs = targetMs + 500L
            rig.finish(m, targetSec - 0.5)

            assertTrue("contradictory clocks must not seek", rig.incoming.seeks.isEmpty())
            assertEquals(listOf("loop-complete"), rig.completions)
            // Contradictory large clocks leave alignment unmeasured.
            assertTrue(rig.session.alignedErrorMs.isNaN())
        }
    }

    @Test
    fun sameSignDriftSeeksAndLeavesAlignmentUnmeasured() {
        Rig().use { rig ->
            val m = rig.session.handoverMixSec + .4
            val targetSec = rig.session.handoverTrack + .4
            val targetMs = (targetSec * 1000).roundToLong()
            // Both clocks 500 ms behind: same sign, both >150.
            rig.incoming.positionMs = targetMs - 500L
            rig.finish(m, targetSec - 0.5)

            assertEquals(listOf(targetMs), rig.incoming.seeks)
            assertEquals(listOf("loop-handover-drift-recovery"), rig.completions)
            // Post-seek position is the target by construction; not a measurement.
            assertTrue(rig.session.alignedErrorMs.isNaN())
        }
    }

    @Test
    fun alignedClocksKeepMeasuredResidual() {
        Rig().use { rig ->
            val m = rig.session.handoverMixSec + .4
            val targetSec = rig.session.handoverTrack + .4
            rig.incoming.positionMs = (targetSec * 1000).roundToLong() + 60L
            rig.finish(m, targetSec + .018)

            assertTrue(rig.incoming.seeks.isEmpty())
            assertEquals(18.0, rig.session.alignedErrorMs, .1)
        }
    }

    private class Rig : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        private val outgoing = Deck()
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
            field("handedOff").setBoolean(controller, true)
            val phase = field("phase")
            phase.set(controller, requireNotNull(phase.type.enumConstants).first { it.toString() == "LOOP_RUNNING" })
        }

        private fun field(name: String) = CrossfadeController::class.java.getDeclaredField(name).apply { isAccessible = true }
        private fun completeReason(): String? = field("lastCompleteReason").get(controller) as String?

        fun finish(m: Double, incomingSec: Double) {
            val nowNanos = System.nanoTime()
            outPort.publishPosition(((session.plan.out.loopStart + m) * 1_000_000).roundToLong(),
                nowNanos, outPort.generation, outPort.clockEpoch)
            inPort.publishPosition((incomingSec * 1_000_000).roundToLong(), nowNanos, inPort.generation, inPort.clockEpoch)
            controller.loopMixDriver.finishLoop()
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
        val seeks = mutableListOf<Long>()
        val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
            when (method.name) {
                "getPlaybackState" -> state
                "getPlaybackParameters" -> PlaybackParameters.DEFAULT
                "getPlayWhenReady" -> true
                "isPlaying" -> state == Player.STATE_READY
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
