package com.music.bitchord.djmix.core.console

import kotlin.math.abs
import kotlin.math.exp

/** Stereo-linked 4x intersample estimate and 3 ms lookahead, using the native club rack's kernel. */
internal class MaestroBusLimiter {
    private val lookahead = MaestroConsoleCore.LOOKAHEAD_FRAMES
    private val ceiling = MaestroConsoleCore.CEILING.toDouble()
    private val delay = DoubleArray(lookahead * 2)
    private val history = DoubleArray(8)
    private val peakFrames = LongArray(lookahead + 2)
    private val peaks = DoubleArray(peakFrames.size)
    private val gainHistory = DoubleArray(16) { 1.0 }
    private val release = 1.0 - exp(-1.0 / (0.075 * MaestroConsoleCore.SAMPLE_RATE))
    private var frame = 0L
    private var peakHead = 0
    private var peakTail = 0
    private var delayIndex = 0
    private var historyIndex = 0
    private var gainIndex = 0
    private var heldGain = 1.0
    private var gainSum = gainHistory.size.toDouble()
    private var limited = false

    fun push(left: Double, right: Double, output: FloatArray, outputIndex: Int): Boolean {
        val delayedLeft = delay[delayIndex]
        val delayedRight = delay[delayIndex + 1]
        delay[delayIndex] = left
        delay[delayIndex + 1] = right
        delayIndex += 2
        if (delayIndex == delay.size) delayIndex = 0

        val peak = estimatePeak(left, right)
        while (peakHead != peakTail && peakFrames[peakHead] < frame - lookahead) peakHead = next(peakHead)
        while (peakHead != peakTail) {
            val previous = if (peakTail == 0) peaks.lastIndex else peakTail - 1
            if (peaks[previous] > peak) break
            peakTail = previous
        }
        peaks[peakTail] = peak
        peakFrames[peakTail] = frame
        peakTail = next(peakTail)

        val target = ceiling / maxOf(ceiling, peaks[peakHead])
        if (target < 1.0 || limited) {
            limited = true
            heldGain = minOf(target, heldGain + release * (1.0 - heldGain))
            if (heldGain >= 1.0 - 1e-12) heldGain = 1.0
            gainSum += heldGain - gainHistory[gainIndex]
            gainHistory[gainIndex] = heldGain
            if (++gainIndex == gainHistory.size) gainIndex = 0
            if (heldGain == 1.0 && gainSum >= gainHistory.size - 1e-12) {
                gainSum = gainHistory.size.toDouble()
                limited = false
            }
        }
        if (frame++ < lookahead) return false
        val gain = gainSum / gainHistory.size
        output[outputIndex] = (delayedLeft * gain).coerceIn(-ceiling, ceiling).toFloat()
        output[outputIndex + 1] = (delayedRight * gain).coerceIn(-ceiling, ceiling).toFloat()
        return true
    }

    private fun estimatePeak(left: Double, right: Double): Double {
        history[historyIndex] = left
        history[historyIndex + 1] = right
        historyIndex = (historyIndex + 2) and 7
        var peak = maxOf(abs(left), abs(right))
        for (sample in history) peak = maxOf(peak, abs(sample))
        if (peak < ceiling / 2.38) return peak
        var leading = 0.0
        var trailing = 0.0
        for (channel in 0..1) {
            val oldest = history[historyIndex + channel]
            val before = history[((historyIndex + 2) and 7) + channel]
            val after = history[((historyIndex + 4) and 7) + channel]
            val latest = history[((historyIndex + 6) and 7) + channel]
            leading = maxOf(leading, abs(before - oldest))
            trailing = maxOf(trailing, abs(latest - after))
            peak = maxOf(peak, abs(-.105 * oldest + .87559804 * before + .27768343 * after - .04828148 * latest))
            peak = maxOf(peak, abs(-.10355339 * oldest + .60355339 * before + .60355339 * after - .10355339 * latest))
            peak = maxOf(peak, abs(-.04828148 * oldest + .27768343 * before + .87559804 * after - .105 * latest))
        }
        return peak + .48 * minOf(leading, trailing)
    }

    private fun next(index: Int): Int = if (index == peaks.lastIndex) 0 else index + 1
}
