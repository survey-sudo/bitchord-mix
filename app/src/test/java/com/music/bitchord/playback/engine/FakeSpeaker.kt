package com.music.bitchord.playback.engine

import android.media.AudioDeviceInfo
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.AudioTimestamp
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player
import com.music.bitchord.playback.djmix.PrepState
import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** The device end of the engine's AudioTrack: takes what the writer gives it and plays it only when told to. */
internal object Speaker {
    private const val CAPACITY = 48_000
    private val ring = FloatArray(CAPACITY * 2)
    private var queued = 0
    private var read = 0
    private var played = 0L
    private var playing = false
    private var writer: Thread? = null
    private var seen = 0L
    private var moved = 0L
    /** Every frame the listener heard, left and right. */
    var heard: (Float, Float) -> Unit = { _, _ -> }
    /** DAC delay line: consumed frames are delivered to [heard] only after [latencyFrames], so the PCM tap measures heard (not head) alignment. */
    private val delayQueue = ArrayDeque<Float>()
    private var delayPushed = 0L
    private var delayDelivered = 0L
    /**
     * Device back-pressure for the deterministic replay: while true the speaker is "playing" but consumes
     * nothing, as an AudioTrack does when its output stalls. [advance] returns 0, the ring fills up and the
     * engine's non-blocking writer sees a full device. Off by default, so nothing else is affected.
     */
    @Volatile var stalled = false
    /** Per-write start-up delay (ms), slept outside the lock: models a writer that needs real time to prime the device buffer before play(). */
    @Volatile var writeDelayMs: Long = 0
    /** Output latency in frames: heard position trails the raw playback head by this much. */
    @Volatile var latencyFrames: Long = 0
    /** When false, getTimestamp reports no valid timestamp and callers must use the latency fallback. */
    @Volatile var timestampValid = true
    /** Timestamps only become valid once this many frames have played (late-reporting outputs). */
    @Volatile var timestampValidFromPlayed: Long = 0
    /** Reported timestamp age in ms: framePosition is the heard position that long ago. */
    @Volatile var timestampAgeMs: Long = 0
    /** Playback head steps: getPlaybackHeadPosition rounds down to this multiple (mixer step). */
    @Volatile var headStepFrames: Long = 0

    @Synchronized fun reset() {
        queued = 0; read = 0; played = 0; playing = false; stalled = false; heard = { _, _ -> }
        writeDelayMs = 0; latencyFrames = 0; timestampValid = true
        timestampValidFromPlayed = 0; timestampAgeMs = 0; headStepFrames = 0
        delayQueue.clear(); delayPushed = 0; delayDelivered = 0
    }

    /** Heard frame position (what Media3's AudioTrackPositionTracker reports): raw head minus output latency. */
    @Synchronized fun heardPosition(): Long = maxOf(0L, played - latencyFrames)
    @Synchronized fun playedFrames(): Long = played
    /** Frames pushed into the DAC delay line since the last flush (0 right after one). */
    @Synchronized fun pushedSinceFlush(): Long = delayPushed
    @Synchronized fun write(data: FloatArray, offset: Int, floats: Int): Int {
        writer = Thread.currentThread()
        val frames = minOf(floats / 2, CAPACITY - queued)
        for (i in 0 until frames * 2) ring[(read * 2 + queued * 2 + i) % ring.size] = data[offset + i]
        queued += frames
        return frames * 2
    }
    /**
     * Mirrors AudioTrack.write(ByteBuffer, sizeInBytes, writeMode): reads interleaved float frames from the
     * buffer's current position, advances that position by the accepted byte count, and returns accepted bytes.
     */
    fun write(buffer: ByteBuffer, sizeInBytes: Int): Int {
        if (writeDelayMs > 0) Thread.sleep(writeDelayMs)
        return synchronized(this) { writeLocked(buffer, sizeInBytes) }
    }

    @Synchronized private fun writeLocked(buffer: ByteBuffer, sizeInBytes: Int): Int {
        writer = Thread.currentThread()
        val start = buffer.position()
        val availBytes = minOf(sizeInBytes, buffer.limit() - start).coerceAtLeast(0)
        val frames = minOf(availBytes / 8, CAPACITY - queued)
        if (frames <= 0) return 0
        val view = buffer.duplicate().order(buffer.order())
        for (i in 0 until frames * 2) {
            ring[(read * 2 + queued * 2 + i) % ring.size] = view.getFloat(start + i * 4)
        }
        queued += frames
        val acceptedBytes = frames * 8
        buffer.position(start + acceptedBytes)
        return acceptedBytes
    }
    @Synchronized fun play() { playing = true }
    @Synchronized fun pause() { playing = false }
    @Synchronized fun flush() {
        queued = 0; read = 0; played = 0; writer = Thread.currentThread()
        delayQueue.clear(); delayPushed = 0; delayDelivered = 0
    }
    @Synchronized fun head(): Int {
        seen = moved
        val step = headStepFrames
        return (if (step > 0) played / step * step else played).toInt()
    }
    @Synchronized fun isPlaying() = playing
    @Synchronized fun queued() = queued

    /** Plays up to [frames]; returns how many there were. */
    fun advance(frames: Int): Int {
        val n: Int
        val thread: Thread?
        synchronized(this) {
            if (!playing || stalled) return 0
            n = minOf(frames, queued)
            for (i in 0 until n) {
                delayQueue.addLast(ring[read * 2])
                delayQueue.addLast(ring[read * 2 + 1])
                read = (read + 1) % CAPACITY
            }
            delayPushed += n
            var deliverable = (delayPushed - latencyFrames - delayDelivered).toInt()
                .coerceIn(0, delayQueue.size / 2)
            while (deliverable > 0) {
                heard(delayQueue.removeFirst(), delayQueue.removeFirst())
                deliverable--
                delayDelivered++
            }
            queued -= n
            played += n
            moved++
            thread = writer
        }
        // The engine publishes a position when its writer next looks at the device. Let it look now.
        val until = System.nanoTime() + 200_000_000L
        while (synchronized(this) { seen != moved && playing } && System.nanoTime() < until) {
            LockSupport.unpark(thread)
            Thread.sleep(0, 200_000)
        }
        return n
    }
}

@Suppress("unused", "UNUSED_PARAMETER")
@Implements(value = AudioTrack::class, callThroughByDefault = false)
internal class FakeSpeakerTrack {
    @Implementation fun getState(): Int = AudioTrack.STATE_INITIALIZED
    @Implementation fun write(data: FloatArray, offset: Int, size: Int, mode: Int): Int = Speaker.write(data, offset, size)
    @Implementation fun write(audioData: ByteBuffer, sizeInBytes: Int, writeMode: Int): Int =
        Speaker.write(audioData, sizeInBytes)
    @Implementation fun play() = Speaker.play()
    @Implementation fun pause() = Speaker.pause()
    @Implementation fun flush() = Speaker.flush()
    @Implementation fun getPlaybackHeadPosition(): Int = Speaker.head()
    @Implementation fun getTimestamp(out: AudioTimestamp): Boolean {
        val heard = Speaker.heardPosition()
        val valid = Speaker.timestampValid && heard > 0 && Speaker.playedFrames() >= Speaker.timestampValidFromPlayed
        val ageFrames = Speaker.timestampAgeMs * 48L
        out.framePosition = maxOf(0L, heard - ageFrames)
        out.nanoTime = if (valid) System.nanoTime() - Speaker.timestampAgeMs * 1_000_000L else 0L
        return valid
    }
    /** Reported device latency incl. one buffer (48_000 frames), as Media3's reflective read sees it. */
    @Implementation fun getLatency(): Int = (Speaker.latencyFrames / 48L + 1_000L).toInt()
    @Implementation fun getBufferSizeInFrames(): Int = 48_000
    @Implementation fun getBufferCapacityInFrames(): Int = 48_000
    @Implementation fun getStartThresholdInFrames(): Int = 480
    @Implementation fun getUnderrunCount(): Int = 0
    @Implementation fun setVolume(gain: Float): Int = AudioTrack.SUCCESS
    @Implementation fun getRoutedDevice(): AudioDeviceInfo? = null
    @Implementation fun addOnRoutingChangedListener(listener: AudioRouting.OnRoutingChangedListener?, handler: Handler?) = Unit
    @Implementation fun removeOnRoutingChangedListener(listener: AudioRouting.OnRoutingChangedListener?) = Unit

    companion object {
        @JvmStatic @Implementation fun getMinBufferSize(rate: Int, channels: Int, format: Int): Int = 7_680
    }
}

/**
 * Called before each virtual tick of [tickMs]. The next song loads on real threads, and a tick takes far less real
 * time than it stands for: left alone, a few real ms of loading become hundreds of ms on the test's clock and the
 * song's end arrives before a song that was in time. While one is loading, time passes no faster than it really
 * does. With the sleep timer on ([stopAfter]) the player loads nothing, and nothing is waited for.
 */
internal fun EnginePlayer.paceWhileLoadingNext(tickMs: Long, stopAfter: Boolean) {
    val looper = shadowOf(Looper.getMainLooper())
    val until = System.nanoTime() + tickMs * 1_000_000L
    while (!stopAfter && isPlaying && nextMediaItemIndex >= 0 && prepState() == PrepState.ANALYZING &&
        System.nanoTime() < until) {
        Thread.sleep(0, 200_000)
        looper.idle()
    }
}

/**
 * Called before each tick of a terminal window (the fixed tick budget after the last operation).
 * Same tick count as before, but counted on the real clock while buffering: a tick taken while a
 * load is still in flight stands for [tickMs] of real time, so the budget cannot expire (in a few
 * real ms) while a decode that is merely slow is still legitimately running. A load that never
 * lands still ends buffering when the budget runs out.
 */
internal fun EnginePlayer.paceWhileBuffering(tickMs: Long) {
    val looper = shadowOf(Looper.getMainLooper())
    val until = System.nanoTime() + tickMs * 1_000_000L
    while (playWhenReady && playbackState == Player.STATE_BUFFERING && System.nanoTime() < until) {
        Thread.sleep(0, 200_000)
        looper.idle()
    }
}

/** A plain mix for the engine to play; see host_scripts.cpp. */
internal object HostScripts {
    external fun fade(out: String, into: String, from: Long, length: Int): Long
}
