package com.music.bitchord.playback.audio

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Always-on output level meter for one [PrecisionAudioSink]: the last 90 s of what the sink hands to
 * the device, as RMS dBFS of three bands (<200 Hz, 200 Hz-4 kHz, >4 kHz) per 50 ms block.
 *
 * It exists so a "Flag this mix" bundle can show what actually left the app around a landing (a
 * "ZAP" is a >30 dB high-band drop within 100 ms) instead of only what the plan intended. It
 * measures the post-DSP Float32 block, before PCM encode, so it is the same signal the delegate is
 * given, minus encoding and dither.
 *
 * ## Threading
 * One writer (the player's playback thread, which owns configure / handleBuffer / flush / reset),
 * any number of readers. [onBlock] allocates nothing: filter state, accumulators and the ring are
 * all sized at construction. [snapshot] is for a control or worker thread; it copies the ring and
 * drops rows the writer may have overwritten during the copy, so it never blocks the writer. If a
 * sink is rebuilt while its predecessor is still writing, rows may be garbled; this is diagnostics
 * only and never affects audio.
 *
 * ## Bands
 * Independent 2nd-order Butterworth biquads (RBJ): low = LP200; mid = HP200 -> LP4k; high = HP4k.
 * Level is the RMS over the first two channels, as plain `20*log10(rms)`: a full-scale sine reads
 * -3.01 dBFS. Cost is ~8 biquad steps per stereo frame.
 */
class OutputMeter(
    val sink: String,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
) {
    /** One published 50 ms block. [posMs] is the track position of the block start, or -1 if unknown. */
    data class Row(
        val sink: String,
        val wallMs: Long,
        val posMs: Long,
        val mediaId: String,
        val audible: Boolean,
        val lowDb: Float,
        val midDb: Float,
        val highDb: Float,
    )

    private class Biquad {
        var b0 = 1.0; var b1 = 0.0; var b2 = 0.0; var a1 = 0.0; var a2 = 0.0
        var z1 = 0.0; var z2 = 0.0

        fun set(low: Boolean, sampleRate: Double, cutoffHz: Double) {
            val w = 2.0 * PI * cutoffHz.coerceAtMost(sampleRate * 0.45) / sampleRate
            val cosW = cos(w)
            val alpha = sin(w) / (2.0 * BUTTERWORTH_Q)
            val a0 = 1.0 + alpha
            if (low) {
                b0 = (1.0 - cosW) / 2.0 / a0; b1 = (1.0 - cosW) / a0; b2 = b0
            } else {
                b0 = (1.0 + cosW) / 2.0 / a0; b1 = -(1.0 + cosW) / a0; b2 = b0
            }
            a1 = -2.0 * cosW / a0
            a2 = (1.0 - alpha) / a0
        }

        fun clear() { z1 = 0.0; z2 = 0.0 }

        fun flushDenormals() {
            if (abs(z1) < 1e-30) z1 = 0.0
            if (abs(z2) < 1e-30) z2 = 0.0
        }

        fun step(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
    }

    // ---- ring storage (parallel primitive arrays; row i lives at i % CAPACITY) ----
    private val ringWallMs = LongArray(CAPACITY)
    private val ringPosMs = LongArray(CAPACITY)
    private val ringMediaSerial = IntArray(CAPACITY)
    private val ringAudible = BooleanArray(CAPACITY)
    private val ringLow = FloatArray(CAPACITY)
    private val ringMid = FloatArray(CAPACITY)
    private val ringHigh = FloatArray(CAPACITY)
    private val published = AtomicLong(0L)

    // ---- writer-owned state ----
    private var head = 0L
    private var sampleRate = 0
    private var meteredChannels = 0
    private var inputChannels = 0
    private var windowFrames = 0
    private var fill = 0
    private var sumLow = 0.0
    private var sumMid = 0.0
    private var sumHigh = 0.0
    private var windowPosUs = NO_POSITION
    private var windowAudible = true
    private var mediaSerial = 0
    private val lp200 = Array(MAX_CHANNELS) { Biquad() }
    private val hp200 = Array(MAX_CHANNELS) { Biquad() }
    private val lp4k = Array(MAX_CHANNELS) { Biquad() }
    private val hp4k = Array(MAX_CHANNELS) { Biquad() }

    @Volatile private var mediaById: Map<Int, String> = emptyMap()

    /** A (re)configured sink. Called on the writer thread; allocation is fine here. */
    fun configure(sampleRateHz: Int, channelCount: Int, mediaId: String?) {
        sampleRate = sampleRateHz
        inputChannels = channelCount.coerceAtLeast(1)
        meteredChannels = inputChannels.coerceAtMost(MAX_CHANNELS)
        windowFrames = if (sampleRateHz > 0) (sampleRateHz * BLOCK_MS / 1000) else 0
        if (sampleRateHz > 0) for (c in 0 until MAX_CHANNELS) {
            lp200[c].set(true, sampleRateHz.toDouble(), LOW_EDGE_HZ)
            hp200[c].set(false, sampleRateHz.toDouble(), LOW_EDGE_HZ)
            lp4k[c].set(true, sampleRateHz.toDouble(), HIGH_EDGE_HZ)
            hp4k[c].set(false, sampleRateHz.toDouble(), HIGH_EDGE_HZ)
        }
        mediaSerial += 1
        mediaById = (mediaById + (mediaSerial to (mediaId ?: ""))).entries
            .sortedByDescending { it.key }.take(MEDIA_SLOTS).associate { it.key to it.value }
        reset()
    }

    /** Drops the partial block and clears filter memory (flush / reset / new stream). The ring stays. */
    fun reset() {
        fill = 0
        sumLow = 0.0; sumMid = 0.0; sumHigh = 0.0
        windowPosUs = NO_POSITION
        for (c in 0 until MAX_CHANNELS) { lp200[c].clear(); hp200[c].clear(); lp4k[c].clear(); hp4k[c].clear() }
    }

    /**
     * Meters [frames] interleaved frames of [samples]. [positionUs] is the track position of the first
     * frame ([NO_POSITION] when unknown). No allocation, no locks.
     */
    fun onBlock(samples: FloatArray, frames: Int, positionUs: Long, audible: Boolean) {
        val rate = sampleRate
        val window = windowFrames
        val metered = meteredChannels
        if (rate <= 0 || window <= 0 || metered <= 0 || frames <= 0) return
        val stride = inputChannels
        var i = 0
        while (i < frames) {
            if (fill == 0) {
                windowPosUs = if (positionUs == NO_POSITION) NO_POSITION else positionUs + i * 1_000_000L / rate
                windowAudible = audible
            }
            val take = minOf(frames - i, window - fill)
            for (f in i until i + take) {
                val base = f * stride
                for (c in 0 until metered) {
                    var x = samples[base + c].toDouble()
                    if (x != x || abs(x) > SANE_SAMPLE) x = 0.0
                    val low = lp200[c].step(x)
                    val mid = lp4k[c].step(hp200[c].step(x))
                    val high = hp4k[c].step(x)
                    sumLow += low * low
                    sumMid += mid * mid
                    sumHigh += high * high
                }
            }
            fill += take
            i += take
            if (fill >= window) publish(window * metered)
        }
    }

    private fun publish(sampleCount: Int) {
        val slot = (head % CAPACITY).toInt()
        ringWallMs[slot] = wallClockMs()
        ringPosMs[slot] = if (windowPosUs == NO_POSITION) -1L else Math.floorDiv(windowPosUs + 500L, 1000L)
        ringMediaSerial[slot] = mediaSerial
        ringAudible[slot] = windowAudible
        ringLow[slot] = toDb(sumLow / sampleCount)
        ringMid[slot] = toDb(sumMid / sampleCount)
        ringHigh[slot] = toDb(sumHigh / sampleCount)
        head += 1
        published.lazySet(head)
        fill = 0
        sumLow = 0.0; sumMid = 0.0; sumHigh = 0.0
        // Flush denormal-range filter memory once per block; silence otherwise decays into it.
        for (c in 0 until MAX_CHANNELS) {
            lp200[c].flushDenormals(); hp200[c].flushDenormals(); lp4k[c].flushDenormals(); hp4k[c].flushDenormals()
        }
    }

    /** Oldest-first copy of the retained rows. Safe to call from any thread. */
    fun snapshot(): List<Row> {
        val end = published.get()
        val start = maxOf(0L, end - CAPACITY)
        val count = (end - start).toInt()
        if (count <= 0) return emptyList()
        val rows = ArrayList<Row>(count)
        val media = mediaById
        for (n in start until end) {
            val slot = (n % CAPACITY).toInt()
            rows += Row(
                sink, ringWallMs[slot], ringPosMs[slot], media[ringMediaSerial[slot]].orEmpty(),
                ringAudible[slot], ringLow[slot], ringMid[slot], ringHigh[slot],
            )
        }
        // Rows the writer lapped while we copied are garbage; the head only moves forward.
        val lapped = ((published.get() - CAPACITY) - start).coerceIn(0L, count.toLong()).toInt()
        return if (lapped > 0) rows.subList(lapped, rows.size).toList() else rows
    }

    companion object {
        const val NO_POSITION: Long = Long.MIN_VALUE
        const val BLOCK_MS = 50
        const val RETAIN_SECONDS = 90
        const val CAPACITY = RETAIN_SECONDS * 1000 / BLOCK_MS
        const val LOW_EDGE_HZ = 200.0
        const val HIGH_EDGE_HZ = 4000.0
        const val FLOOR_DB = -120f
        private const val MAX_CHANNELS = 2
        private const val MEDIA_SLOTS = 8
        private const val SANE_SAMPLE = 1.0e3
        private val BUTTERWORTH_Q = 1.0 / sqrt(2.0)

        private fun toDb(meanSquare: Double): Float =
            if (meanSquare <= 1e-12) FLOOR_DB else (10.0 * log10(meanSquare)).toFloat().coerceAtLeast(FLOOR_DB)
    }
}

/**
 * The two decks' meters. They are process-wide and keyed by deck rather than owned by a sink, so a
 * player rebuild keeps the ring: a flag raised right after a rebuild still sees the mix that came
 * before it. Deck "A" is the player built with `transitionFilterA`, "B" the other; which one is
 * audible at a given moment is recorded per row.
 */
object OutputMeters {
    val deckA = OutputMeter("A")
    val deckB = OutputMeter("B")
    /** The continuous engine's single output (it renders both decks itself). */
    val engine = OutputMeter("E")

    fun forDeck(a: Boolean): OutputMeter = if (a) deckA else deckB

    /** Both decks' rows, oldest first. */
    fun snapshot(): List<OutputMeter.Row> = (deckA.snapshot() + deckB.snapshot() + engine.snapshot()).sortedBy { it.wallMs }
}
