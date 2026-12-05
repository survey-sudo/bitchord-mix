package com.music.bitchord.playback.maestro

import com.music.bitchord.djmix.core.console.MaestroConsoleCore
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val MAESTRO_FRAME_BYTES = Float.SIZE_BYTES * 2

internal interface MaestroPcmOutput {
    fun playbackHead(): Int
    fun write(pcm: ByteBuffer, bytes: Int): Int
}

/** Preallocated, single-consumer transport, independent of the Android track for JVM tests. */
internal class MaestroRenderPump(
    private val core: MaestroConsoleCore,
    private val clock: MaestroOutputClock,
    private val automation: MaestroAutomationQueue,
    private val trackBufferFrames: Int,
    private val blockFrames: Int,
    deckCapacityFrames: Int,
) {
    init {
        require(trackBufferFrames > 0 && blockFrames > 0)
    }

    private val historyFrames = trackBufferFrames + blockFrames + MaestroConsoleCore.LOOKAHEAD_FRAMES + 1
    val deckA = MaestroDeckAdapter(deckCapacityFrames, historyFrames, clock)
    val deckB = MaestroDeckAdapter(deckCapacityFrames, historyFrames, clock)
    private val samplesA = FloatArray(blockFrames * 2)
    private val samplesB = FloatArray(blockFrames * 2)
    private val mix = FloatArray(blockFrames * 2)
    private val pcm = ByteBuffer.allocateDirect(blockFrames * MAESTRO_FRAME_BYTES).order(ByteOrder.nativeOrder())
    private val floatView = pcm.asFloatBuffer()

    init {
        pcm.limit(0)
    }

    /** At most one render block and one nonblocking write. False means retry on the next wakeup. */
    fun step(output: MaestroPcmOutput): Boolean {
        clock.updatePlaybackHead(output.playbackHead())
        val available = (trackBufferFrames - (clock.submittedFrames - clock.heardFrames)).toInt()
        if (available == 0) return false

        if (!pcm.hasRemaining()) {
            val frame = core.nextOutputFrame
            if (!automation.claimBlock(frame + blockFrames)) return false
            deckA.render(frame, samplesA, blockFrames)
            deckB.render(frame, samplesB, blockFrames)
            val frames = core.render(samplesA, samplesB, blockFrames, mix, automation = automation)
            if (frames == 0) return true
            floatView.clear()
            floatView.put(mix, 0, frames * 2)
            pcm.position(0)
            pcm.limit(frames * MAESTRO_FRAME_BYTES)
        }

        val bytes = minOf(pcm.remaining(), available * MAESTRO_FRAME_BYTES)
        val before = pcm.position()
        val written = output.write(pcm, bytes)
        check(written in 0..bytes && written % MAESTRO_FRAME_BYTES == 0 && pcm.position() - before == written) {
            "Unexpected output write result: $written bytes (requested $bytes)"
        }
        if (written == 0) return false
        clock.recordWrite(written / MAESTRO_FRAME_BYTES)
        return true
    }
}
