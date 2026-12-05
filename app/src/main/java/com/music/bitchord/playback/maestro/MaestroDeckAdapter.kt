package com.music.bitchord.playback.maestro

import com.music.bitchord.djmix.core.console.MaestroConsoleCore
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.roundToLong

/**
 * Media3-shaped, not a second AudioSink or output owner. Serialize all producer operations on this
 * deck's decoder thread. The console is the only consumer. Upstream converts to interleaved stereo
 * little-endian float PCM at 48 kHz, and applies tempo/pitch processing before handing off buffers.
 *
 * - [handleBuffer] maps to `AudioSink.handleBuffer`: false means retry the same ByteBuffer, media
 *   PTS and generation, from its advanced position. The PTS names the first frame of that buffer.
 * - [flush] maps to a seek/discontinuity: capture [generation] when admitting decoder output;
 *   an older callback is discarded. Neither a seek nor [pause] can retract committed samples.
 * - [setPlaybackParameters] records the upstream processor's effective speed for subsequent
 *   buffers. Pitch and tempo processing (and effective-parameter negotiation) stay upstream.
 * - [pause] and [play] gate consumption on this deck independently of the other deck and output.
 * - [getCurrentPositionUs] maps the shared playback-head boundary back to the deck's PTS after
 *   limiter and track buffering; silence from starvation or pause does not advance media time.
 *   This is track-playhead time, not an estimate of downstream Bluetooth/DAC latency.
 * - [playToEndOfStream] seals input. [isEnded] waits for its final PCM to reach the shared head.
 */
class MaestroDeckAdapter internal constructor(
    capacityFrames: Int,
    historyFrames: Int,
    private val clock: MaestroOutputClock,
) {
    init {
        require(capacityFrames in 2..1_048_576 && capacityFrames and (capacityFrames - 1) == 0)
        require(historyFrames > 0)
    }

    private val ringMask = capacityFrames - 1
    private val pcm = FloatArray(capacityFrames * 2)
    private val mediaEnds = LongArray(capacityFrames)
    private val generations = LongArray(capacityFrames)
    private val history = HeardHistory(historyFrames)

    @Volatile private var publishedWrite = 0L
    @Volatile private var releasedRead = 0L
    @Volatile private var control = Control(0L, 0L, POSITION_NOT_SET, playing = false, eos = false)
    @Volatile private var audioEndGeneration = -1L
    @Volatile private var audioEndFrame = 0L

    private var speed = 1.0
    private var pendingBuffer: ByteBuffer? = null
    private var pendingPtsUs = 0L
    private var pendingFrame = 0L
    private var pendingMicrosPerFrame = 0.0
    private var renderGeneration = -1L
    private var renderedPositionUs = POSITION_NOT_SET

    val generation: Long get() = control.generation

    fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, generation: Long): Boolean {
        val state = control
        if (generation != state.generation) {
            buffer.position(buffer.limit())
            return true
        }
        val pending = pendingBuffer
        if (pending == null && !buffer.hasRemaining()) return true
        check(!state.eos) { "Flush the deck before submitting more PCM after EOS" }
        if (pending == null) {
            require(buffer.order() == ByteOrder.LITTLE_ENDIAN && buffer.remaining() % MAESTRO_FRAME_BYTES == 0)
            pendingBuffer = buffer
            pendingPtsUs = presentationTimeUs
            pendingFrame = 0L
            pendingMicrosPerFrame = 1_000_000.0 * speed / MaestroConsoleCore.SAMPLE_RATE
        } else {
            check(pending === buffer && pendingPtsUs == presentationTimeUs) { "Retry the same buffer and PTS after backpressure" }
        }
        var write = publishedWrite
        val count = minOf(buffer.remaining() / MAESTRO_FRAME_BYTES, pcm.size / 2 - (write - releasedRead).toInt())
        repeat(count) {
            val slot = write.toInt() and ringMask
            pcm[slot * 2] = buffer.float
            pcm[slot * 2 + 1] = buffer.float
            mediaEnds[slot] = pendingPtsUs + (++pendingFrame * pendingMicrosPerFrame).roundToLong()
            generations[slot] = generation
            write++
        }
        publishedWrite = write
        if (buffer.hasRemaining()) return false
        pendingBuffer = null
        return true
    }

    /** Clears queued PCM/EOS for this deck only, preserving play/pause and tempo settings. */
    fun flush(positionUs: Long = POSITION_NOT_SET): Long {
        pendingBuffer = null
        val state = control
        val next = state.generation + 1
        control = Control(next, publishedWrite, positionUs, state.playing, eos = false)
        return next
    }

    /** Applies the upstream processor's effective speed to future buffers; the mixer never stretches PCM. */
    fun setPlaybackParameters(speed: Float, pitch: Float) {
        require(speed.isFinite() && speed > 0f && pitch.isFinite() && pitch > 0f)
        this.speed = speed.toDouble()
    }

    fun pause() { control = control.copy(playing = false) }
    fun play() { control = control.copy(playing = true) }

    fun playToEndOfStream() {
        check(pendingBuffer == null) { "Retry the pending buffer before signalling EOS" }
        control = control.copy(eos = true)
    }

    fun isEnded(): Boolean {
        val state = control
        return state.eos && !hasPendingData(state) && control === state
    }

    fun hasPendingData(): Boolean = hasPendingData(control)

    private fun hasPendingData(state: Control): Boolean =
        publishedWrite > maxOf(state.firstRingFrame, releasedRead) ||
            (audioEndGeneration == state.generation && audioEndFrame > clock.heardFrames)

    /** Media timestamp at the shared playback-head boundary; starvation and pause freeze it. */
    fun getCurrentPositionUs(): Long {
        while (true) {
            val state = control
            val boundary = clock.heardFrames
            val position = history.read(boundary, state.generation)
            if (control.generation != state.generation) continue
            if (position != POSITION_NOT_SET) return position
            if (clock.heardFrames == boundary) return state.anchorUs
        }
    }

    internal fun render(outputFrame: Long, output: FloatArray, frames: Int) {
        val state = control
        if (renderGeneration != state.generation) {
            renderGeneration = state.generation
            renderedPositionUs = state.anchorUs
        }
        var read = maxOf(releasedRead, state.firstRingFrame)
        val write = publishedWrite
        var index = 0
        if (state.playing) {
            while (index < frames && read < write) {
                val slot = read.toInt() and ringMask
                if (generations[slot] != state.generation) break
                output[index * 2] = pcm[slot * 2]
                output[index * 2 + 1] = pcm[slot * 2 + 1]
                renderedPositionUs = mediaEnds[slot]
                history.write(outputFrame + index + 1, state.generation, renderedPositionUs)
                index++
                read++
            }
        }
        if (index > 0) {
            audioEndFrame = outputFrame + index
            audioEndGeneration = state.generation
        }
        while (index < frames) {
            output[index * 2] = 0f
            output[index * 2 + 1] = 0f
            history.write(outputFrame + index + 1, state.generation, renderedPositionUs)
            index++
        }
        releasedRead = read
    }

    private data class Control(
        val generation: Long,
        val firstRingFrame: Long,
        val anchorUs: Long,
        val playing: Boolean,
        val eos: Boolean,
    )

    private class HeardHistory(capacity: Int) {
        private val boundaries = AtomicLongArray(capacity)
        private val generations = AtomicLongArray(capacity)
        private val positions = AtomicLongArray(capacity)

        fun write(boundary: Long, generation: Long, positionUs: Long) {
            val slot = (boundary % boundaries.length()).toInt()
            boundaries.set(slot, -1)
            generations.set(slot, generation)
            positions.set(slot, positionUs)
            boundaries.set(slot, boundary)
        }

        fun read(boundary: Long, generation: Long): Long {
            if (boundary == 0L) return POSITION_NOT_SET
            val slot = (boundary % boundaries.length()).toInt()
            if (boundaries.get(slot) != boundary || generations.get(slot) != generation) return POSITION_NOT_SET
            val position = positions.get(slot)
            return if (boundaries.get(slot) == boundary) position else POSITION_NOT_SET
        }
    }

    companion object {
        const val POSITION_NOT_SET = Long.MIN_VALUE
    }
}
