package com.music.bitchord.djmix.core.analysis

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * vc108 Wave 1-C: minimal pure-Kotlin DSP primitives shared by the perception
 * helpers (VocalPhraseTracker, PerBeatFeatures, BeatGridSnap).
 *
 * Deliberately dependency-free and allocation-light: the perception pass runs
 * on the phone's analysis worker next to ORT inference, so every helper works
 * in-place on caller-owned buffers wherever it can.
 */
internal object Dsp {

    private class FftPlan(n: Int) {
        val reverse = IntArray(n).also { rev ->
            for (i in 1 until n) rev[i] = (rev[i shr 1] shr 1) or ((i and 1) * (n shr 1))
        }
        val real = DoubleArray(n / 2) { cos(-2.0 * PI * it / n) }
        val imag = DoubleArray(n / 2) { sin(-2.0 * PI * it / n) }
    }

    // One immutable, thread-safe lazy plan per analysis size. Don't retain unbounded scratch
    // for unusually large caller-selected transforms.
    private val fftPlans = Array(17) { logSize -> lazy { FftPlan(1 shl logSize) } }

    /** In-place iterative radix-2 FFT. [re]/[im] must have equal power-of-two lengths. */
    fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        require(n != 0 && (n and (n - 1)) == 0 && im.size == n) { "Invalid FFT sizes $n/${im.size}" }
        val plan = fftPlans.getOrNull(n.countTrailingZeroBits())?.value ?: FftPlan(n)
        for (i in 1 until n) {
            val j = plan.reverse[i]
            if (i < j) {
                val tRe = re[i]; re[i] = re[j]; re[j] = tRe
                val tIm = im[i]; im[i] = im[j]; im[j] = tIm
            }
        }
        var half = 1
        while (half < n) {
            val len = half shl 1
            val stride = n / len
            for (base in 0 until n step len) {
                for (off in 0 until half) {
                    val i = base + off
                    val j = i + half
                    val wr = plan.real[off * stride]
                    val wi = plan.imag[off * stride]
                    val tr = re[j] * wr - im[j] * wi
                    val ti = re[j] * wi + im[j] * wr
                    re[j] = re[i] - tr
                    im[j] = im[i] - ti
                    re[i] += tr
                    im[i] += ti
                }
            }
            half = len
        }
    }

    /** Periodic Hann window of length [n]. */
    fun hann(n: Int): DoubleArray = DoubleArray(n) { i -> 0.5 - 0.5 * cos(2.0 * PI * i / n) }

    /** dBFS of an RMS amplitude, floored so digital silence reads far below any gate. */
    fun dbFromRms(rms: Double): Double = 20.0 * log10(rms + 1e-9)

    /** RMS of [from, until) in [samples]. */
    fun rms(samples: FloatArray, from: Int, until: Int): Double {
        if (until <= from) return 0.0
        var acc = 0.0
        for (i in from until until) {
            val v = samples[i].toDouble()
            acc += v * v
        }
        return sqrt(acc / (until - from))
    }

    /**
     * Value at [fraction] (0..1) of the sorted ascending [values], linearly
     * interpolated between neighbours. Returns 0 for empty input.
     */
    fun percentile(values: DoubleArray, fraction: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.copyOf().also { it.sort() }
        val pos = (sorted.size - 1) * fraction.coerceIn(0.0, 1.0)
        val lo = kotlin.math.floor(pos).toInt()
        val hi = kotlin.math.ceil(pos).toInt()
        if (lo == hi) return sorted[lo]
        return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo)
    }

    /** One-pole low-pass coefficient for [cutoffHz] at [sampleRate]. */
    fun lowPassCoefficient(cutoffHz: Double, sampleRate: Double): Double =
        1.0 - kotlin.math.exp(-2.0 * PI * cutoffHz / sampleRate)

    /**
     * Reusable windowed analysis frame: hann-windowed [frameSize] samples from
     * [samples] starting at [start], FFT'd in-place into [re]/[im] (caller
     * sized buffers; contents overwritten). Returns false when the frame does
     * not fit, leaving the buffers zeroed.
     */
    fun windowedFrame(
        samples: FloatArray,
        start: Int,
        frameSize: Int,
        window: DoubleArray,
        re: DoubleArray,
        im: DoubleArray,
    ): Boolean {
        if (start < 0 || start + frameSize > samples.size || window.size != frameSize) {
            re.fill(0.0); im.fill(0.0)
            return false
        }
        for (i in 0 until frameSize) {
            re[i] = samples[start + i].toDouble() * window[i]
            im[i] = 0.0
        }
        fft(re, im)
        return true
    }
}
