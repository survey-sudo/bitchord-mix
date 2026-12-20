package com.music.bitchord.playback.engine

import android.media.AudioDeviceInfo
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Handler
import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport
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
    /**
     * Device back-pressure for the deterministic replay: while true the speaker is "playing" but consumes
     * nothing, as an AudioTrack does when its output stalls. [advance] returns 0, the ring fills up and the
     * engine's non-blocking writer sees a full device. Off by default, so nothing else is affected.
     */
    @Volatile var stalled = false

    @Synchronized fun reset() { queued = 0; read = 0; played = 0; playing = false; stalled = false; heard = { _, _ -> } }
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
    @Synchronized fun write(buffer: ByteBuffer, sizeInBytes: Int): Int {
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
    @Synchronized fun flush() { queued = 0; read = 0; played = 0; writer = Thread.currentThread() }
    @Synchronized fun head(): Int { seen = moved; return played.toInt() }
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
                heard(ring[read * 2], ring[read * 2 + 1])
                read = (read + 1) % CAPACITY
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

/** A plain mix for the engine to play; see host_scripts.cpp. */
internal object HostScripts {
    external fun fade(out: String, into: String, from: Long, length: Int): Long
}
