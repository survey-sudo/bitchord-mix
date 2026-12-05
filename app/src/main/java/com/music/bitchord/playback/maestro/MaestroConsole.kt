package com.music.bitchord.playback.maestro

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import com.music.bitchord.djmix.core.console.ConsoleGainEvent
import com.music.bitchord.djmix.core.console.MaestroConsoleCore
import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport

/**
 * Owns one streaming AudioTrack for both decks. Its 48 kHz stereo float format keeps the DSP
 * output in float through the Android handoff, without PCM16 quantization or a per-sample convert/
 * dither pass. It is not a claim that the device mixer or DAC stays in float or at 48 kHz.
 *
 * Construct, control and close on a single non-render owner thread. Prime the decks and queue
 * initial automation before [playOutput]. While running, silence from paused/starved decks
 * still advances the output timeline and drains the limiter; [pauseOutput] parks the transport
 * without resetting that timeline. Deck pause/seek cannot retract already committed audio.
 */
class MaestroConsole(
    initialCrossfade: Float = 0f,
    crossfadeCorrelation: Float = 0f,
    audioAttributes: AudioAttributes = musicAttributes(),
) : AutoCloseable {
    private val core = MaestroConsoleCore(initialCrossfade, crossfadeCorrelation)
    private val clock = MaestroOutputClock()
    private val automation = MaestroAutomationQueue(AUTOMATION_EVENTS)
    private val track = createTrack(audioAttributes)
    private val pump = try {
        MaestroRenderPump(core, clock, automation, track.bufferSizeInFrames, BLOCK_FRAMES, DECK_CAPACITY_FRAMES)
    } catch (failure: Throwable) {
        track.release()
        throw failure
    }
    private val output = object : MaestroPcmOutput {
        override fun playbackHead(): Int = track.playbackHeadPosition
        override fun write(pcm: ByteBuffer, bytes: Int): Int = track.write(pcm, bytes, AudioTrack.WRITE_NON_BLOCKING)
    }

    val deckA: MaestroDeckAdapter get() = pump.deckA
    val deckB: MaestroDeckAdapter get() = pump.deckB
    val audioSessionId: Int = track.audioSessionId

    /** Next frame safe to schedule against; includes the pending block and limiter lookahead. */
    val firstUncommittedOutputFrame: Long get() = automation.firstUncommittedOutputFrame
    val submittedOutputFrames: Long get() = clock.submittedFrames
    val heardOutputFrames: Long get() = clock.heardFrames

    @Volatile
    var outputFailure: RuntimeException? = null
        private set

    @Volatile private var playing = false
    @Volatile private var closing = false
    private val renderThread = Thread(::render, "MaestroConsole-render").apply { start() }

    /** Single producer; accepted events are FIFO and must have non-decreasing frame numbers. */
    fun schedule(event: ConsoleGainEvent): MaestroScheduleResult =
        if (closing) MaestroScheduleResult.CLOSED else automation.schedule(event)

    fun playOutput() {
        if (closing) return
        playing = true
        LockSupport.unpark(renderThread)
    }

    fun pauseOutput() {
        playing = false
        LockSupport.unpark(renderThread)
    }

    /** Waits for the render thread to release the track. Call off the UI and decoder threads. */
    override fun close() {
        closing = true
        LockSupport.unpark(renderThread)
        renderThread.join()
    }

    private fun render() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            var trackPlaying = false
            while (!closing) {
                if (!playing) {
                    if (trackPlaying) {
                        track.pause()
                        clock.updatePlaybackHead(output.playbackHead())
                        trackPlaying = false
                    }
                    LockSupport.park()
                    continue
                }
                if (!trackPlaying) {
                    track.play()
                    trackPlaying = true
                }
                if (!pump.step(output)) LockSupport.parkNanos(OUTPUT_RETRY_NANOS)
            }
        } catch (failure: RuntimeException) {
            outputFailure = failure
        } finally {
            closing = true
            track.release()
        }
    }

    private companion object {
        const val BLOCK_FRAMES = 256
        const val TRACK_BUFFER_FRAMES = 1024
        const val DECK_CAPACITY_FRAMES = 8192
        const val AUTOMATION_EVENTS = 256
        const val OUTPUT_RETRY_NANOS = 1_000_000L

        fun musicAttributes(): AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        fun createTrack(attributes: AudioAttributes): AudioTrack {
            val channelMask = AudioFormat.CHANNEL_OUT_STEREO
            val encoding = AudioFormat.ENCODING_PCM_FLOAT
            val sampleRate = MaestroConsoleCore.SAMPLE_RATE
            val minimumBytes = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
            check(minimumBytes > 0) { "48 kHz stereo float AudioTrack unavailable: $minimumBytes" }
            val bufferFrames = maxOf(TRACK_BUFFER_FRAMES, (minimumBytes - 1) / MAESTRO_FRAME_BYTES + 1)
            val track = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(AudioFormat.Builder().setEncoding(encoding).setSampleRate(sampleRate)
                    .setChannelMask(channelMask).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufferFrames * MAESTRO_FRAME_BYTES)
                .build()
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                error("48 kHz stereo float AudioTrack failed to initialize")
            }
            return track
        }
    }
}
