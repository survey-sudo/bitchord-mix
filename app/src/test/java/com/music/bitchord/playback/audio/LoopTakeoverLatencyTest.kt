package com.music.bitchord.playback.audio

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import com.music.bitchord.playback.djmix.testPreparedLoopSession
import com.music.bitchord.playback.smart.LoopMix
import com.music.bitchord.playback.loopmix.LoopMixPort
import com.music.bitchord.playback.loopmix.LoopMixRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * The renderer ends in a lookahead true-peak limiter: render(F) returns the deck's
 * mix at F - latency. The outgoing sink has to ask that far ahead, or the 25 ms
 * takeover crossfade blends the song with a deck a few ms late (a comb filter) and
 * the whole mix then plays late against the song it came from.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class LoopTakeoverLatencyTest {
    /** A renderer whose output is [song] delayed by [LATENCY]: what the native limiter does. */
    private class DelayedRenderer(private val song: (Long) -> Float) : LoopMixRenderer.Readout {
        val calls = mutableListOf<Pair<Long, Int>>()
        override fun firstFrame() = -BLOCK * 3L
        override fun heard(index: Int) = 0.0
        override fun exitGateViolations() = 0
        override fun limiterLatencyFrames() = LATENCY
        override fun render(frame: Long, interleaved: FloatArray, offset: Int, frames: Int) {
            calls += frame to frames
            repeat(frames) { i ->
                val value = song(frame + i - LATENCY)
                interleaved[(offset + i) * 2] = value
                interleaved[(offset + i) * 2 + 1] = value * -0.5f
            }
        }
    }

    private class Collector {
        val samples = mutableListOf<Float>()
        val sink: AudioSink = Proxy.newProxyInstance(
            AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getFormatSupport" -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                "supportsFormat" -> true
                "handleBuffer" -> {
                    val buffer = (args!![0] as ByteBuffer).order(ByteOrder.nativeOrder())
                    while (buffer.hasRemaining()) samples += buffer.float
                    true
                }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    else -> null
                }
            }
        } as AudioSink
    }

    private class Run(val frames: List<Float>, val renderer: DelayedRenderer, val port: LoopMixPort) {
        /** Left channel at sink frame [frame] (0 = the loop start); the first captured frame is -[PRE]. */
        fun at(frame: Long): Float = frames[((frame + PRE) * 2).toInt()]
        val count: Int get() = frames.size / 2
    }

    /**
     * Streams [PRE] frames of [song] through the sink, takes over at frame 0, then
     * collects what the generated path writes; [offsetFrames] is the arm's compensation.
     */
    private fun takeover(song: (Long) -> Float, offsetFrames: Long): Run {
        val delegate = Collector()
        val chain = DspChain()
        val sink = PrecisionAudioSink(delegate.sink, chain, enableFloatOutput = true, isAudible = { false })
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setPcmEncoding(C.ENCODING_PCM_FLOAT).setChannelCount(2).setSampleRate(RATE).build()
        sink.configure(AudioSink.AudioSinkConfig.Builder(format).build())
        val readout = DelayedRenderer(song)
        val renderer = LoopMixRenderer(RATE, readout)
        val port = chain.transition.loop
        port.armOutgoing(LoopMixPort.OutArm(renderer, TAKEOVER_US, RATE, readout.firstFrame(), offsetFrames))
        for (startFrame in -PRE until 0L step BLOCK.toLong()) {
            val buffer = ByteBuffer.allocateDirect(BLOCK * 8).order(ByteOrder.nativeOrder())
            repeat(BLOCK) { i ->
                val value = song(startFrame + i)
                buffer.putFloat(value).putFloat(value * -0.5f)
            }
            buffer.flip()
            // 48 frames per 1 ms, so block starts are exact microseconds.
            sink.handleBuffer(buffer, TAKEOVER_US + startFrame / 48 * 1000, 1)
        }
        assertTrue("the last song block reaches frame 0", port.tookOver)
        // One more call: the renderer's own blocks follow the splice.
        sink.handleBuffer(ByteBuffer.allocateDirect(BLOCK * 8).order(ByteOrder.nativeOrder()), TAKEOVER_US, 1)
        val run = Run(delegate.samples.toList(), readout, port)
        renderer.close()
        return run
    }

    private fun maxDeviation(run: Run, song: (Long) -> Float): Float {
        var worst = 0f
        for (frame in -PRE until run.count - PRE) {
            worst = maxOf(worst, abs(run.at(frame) - song(frame)))
        }
        return worst
    }

    private fun maxSlopeError(run: Run, slope: Float): Float {
        var worst = 0f
        for (frame in -PRE until run.count - PRE - 1) {
            worst = maxOf(worst, abs((run.at(frame + 1) - run.at(frame)) - slope))
        }
        return worst
    }

    @Test fun `compensated takeover hands the delegate one unbroken ramp`() {
        val run = takeover(::ramp, LATENCY.toLong())

        // The renderer was asked LATENCY frames ahead of the sink, block after block.
        assertEquals(-PRE + LATENCY.toLong(), run.renderer.calls.first().first)
        assertTrue("splice and generated blocks are contiguous", run.renderer.calls.zipWithNext()
            .all { (a, b) -> b.first == a.first + a.second })
        // Three splice blocks (frames -2880..-1), then the generated stretch from sink frame 0.
        assertEquals("first generated block starts at sink frame 0", LATENCY.toLong(), run.renderer.calls[3].first)

        assertTrue("the splice and the generated stretch were both written", run.count > PRE.toInt() + 1024)
        assertEquals("heard == sink: every frame is the song's own sample", 0f, maxDeviation(run, ::ramp), 1e-6f)
        assertEquals("no bend in the ramp across the crossfade or the takeover", 0f, maxSlopeError(run, SLOPE), 5e-7f)
    }

    @Test fun `without the offset the same renderer bends the ramp and runs late`() {
        // The control: this is what the sink did before OutArm.latencyFrames, and
        // it must fail the assertions the compensated run passes.
        val run = takeover(::ramp, 0L)

        assertTrue(
            "the mix would play $LATENCY frames late",
            maxDeviation(run, ::ramp) > LATENCY * SLOPE * 0.9f,
        )
        assertTrue("the crossfade bends the ramp", maxSlopeError(run, SLOPE) > 5e-7f)
    }

    @Test fun `splice diagnostics read zero lag with the offset and the full latency without`() {
        val aligned = takeover(::noise, LATENCY.toLong()).port.spliceLag()
        assertNotNull(aligned)
        assertEquals(0, aligned!!.first)
        assertTrue("correlation ${aligned.second}", aligned.second > 0.999)

        val late = takeover(::noise, 0L).port.spliceLag()
        assertNotNull(late)
        assertEquals("positive: the deck late", LATENCY, late!!.first)
        assertTrue("correlation ${late.second}", late.second > 0.999)
    }

    @Test fun `attach arms the sink with the limiter latency and the clock reads deck time`() {
        val pick = LoopMix.Pick(100.0, 108.0, 4, 0.5, 120.0, 0.0, LoopMix.Check.MASK)
        val session = testPreparedLoopSession(
            LoopMix.Plan(pick, pick.copy(loopStart = 12.0, loopEnd = 20.0), 1.0, 4, 4, 4, 12,
                adoptionAtOverrideSec = 20.0),
            "out", "in", RATE, latencyFrames = LATENCY,
        )
        val outPort = LoopMixPort()
        val inPort = LoopMixPort()
        session.attach(outPort, inPort)
        try {
            assertEquals(LATENCY.toLong(), outPort.outArm!!.latencyFrames)
            assertEquals(LATENCY.toLong(), session.limiterLatencyFrames)

            // The sink's clock already is deck time: the incoming target has no latency term.
            val m = session.handoverMixSec + 0.4
            val now = System.nanoTime()
            outPort.publishPosition(
                ((session.plan.out.loopStart + m) * 1_000_000).roundToLong(), now, outPort.generation, outPort.clockEpoch,
            )
            assertEquals(
                session.handoverTrack + 0.4,
                session.incomingTrackNow(now, outgoingPlaying = false)!!,
                1e-6,
            )
        } finally {
            session.close()
        }
    }

    companion object {
        private const val RATE = 48_000
        private const val LATENCY = 144
        private const val BLOCK = 960
        private const val PRE = BLOCK * 3L
        private const val TAKEOVER_US = 2_000_000L
    }
}

private const val SLOPE = 1f / 65536f

private fun ramp(frame: Long): Float = frame * SLOPE

/** Broadband and non-repeating: only the true alignment correlates. */
private fun noise(frame: Long): Float {
    var x = (frame * 2654435761L) xor 0x5DEECE66DL
    x = x xor (x ushr 17)
    x *= -0x61c8864680b583ebL
    x = x xor (x ushr 29)
    return ((x and 0xFFFFL).toFloat() / 65536f - 0.5f) * 0.5f
}
