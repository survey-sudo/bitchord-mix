package com.music.bitchord.playback.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

/**
 * Always-on, allocation-free pre-sink true-peak meter for the continuous engine's writer
 * thread (the exact post-DSP float32 samples handed to AudioTrack).
 *
 * 4x polyphase interpolation with a 12-tap Hann-windowed sinc per phase — the same
 * BS.1770-4 Annex 2 approach as the native `TruePeakFir`/`TruePeakDetector` — evaluated on a
 * 12-sample streaming ring per channel. `onBlock` never allocates or blocks; `maxPeak` is a
 * monotonic per-output-run maximum (reset on a new engine run). Measurement only: it never
 * modifies the samples it reads.
 */
internal class PreSinkTruePeakMeter {
    private val left = FloatArray(12)
    private val right = FloatArray(12)
    private var writePos = 0
    private var filled = 0

    @Volatile var maxPeak: Float = 0f
        private set

    fun reset() {
        left.fill(0f)
        right.fill(0f)
        writePos = 0
        filled = 0
        maxPeak = 0f
    }

    /** Audio-thread entry point: never blocks, never allocates. */
    fun onBlock(samples: FloatArray, frames: Int) {
        if (frames <= 0) return
        var peak = maxPeak
        var pos = writePos
        var count = filled
        for (f in 0 until frames) {
            val l = samples[f * 2]
            val r = samples[f * 2 + 1]
            left[pos] = if (l.isFinite()) l else 0f
            right[pos] = if (r.isFinite()) r else 0f
            pos += 1
            if (pos == 12) pos = 0
            if (count < 12) count += 1
            if (count >= 12) {
                val lp = peakAt(left, pos)
                if (lp > peak) peak = lp
                val rp = peakAt(right, pos)
                if (rp > peak) peak = rp
            }
        }
        writePos = pos
        filled = count
        if (peak > maxPeak) maxPeak = peak
    }

    /** Peak over the centre sample and the three inter-sample points to its successor. */
    private fun peakAt(ring: FloatArray, windowStart: Int): Float {
        // The 12 retained slots in chronological order are x[0..11] = m-5 .. m+6,
        // where m is the centre sample x[5] six samples behind the just-written one.
        var peak = abs(ring[(windowStart + 5) % 12])
        for (phase in 0 until 3) {
            var y = 0f
            val offset = phase * 12
            for (k in 0 until 12) {
                y += COEF[offset + k] * ring[(windowStart + k) % 12]
            }
            val a = abs(y)
            if (a > peak) peak = a
        }
        return peak
    }

    fun currentDbtp(): Float {
        val p = maxPeak
        if (p <= 1e-6f) return -120f
        return (20.0 * log10(p.toDouble())).toFloat().coerceIn(-120f, 6f)
    }

    companion object {
        private val COEF = FloatArray(36)

        init {
            for (phase in 1..3) {
                val frac = phase / 4.0
                val raw = DoubleArray(12)
                var sum = 0.0
                for (k in 0 until 12) {
                    val d = (k - 5) - frac
                    val sinc = if (abs(d) < 1e-12) 1.0 else sin(PI * d) / (PI * d)
                    val w = if (abs(d / 6.0) < 1.0) 0.5 * (1.0 + cos(PI * d / 6.0)) else 0.0
                    raw[k] = sinc * w
                    sum += raw[k]
                }
                for (k in 0 until 12) {
                    COEF[(phase - 1) * 12 + k] = (raw[k] / sum).toFloat()
                }
            }
        }
    }
}
