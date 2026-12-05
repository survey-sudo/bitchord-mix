package com.music.bitchord.djmix.core.console

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Allocation-free after construction; one caller supplies sequential interleaved stereo blocks. */
class MaestroConsoleCore(
    initialCrossfade: Float = 0f,
    private val crossfadeCorrelation: Float = 0f,
) {
    init {
        require(initialCrossfade in 0f..1f && crossfadeCorrelation in 0f..1f)
    }

    private val ramps = arrayOf(
        ConsoleGainRamp(1.0), ConsoleGainRamp(0.0),
        ConsoleGainRamp(1.0), ConsoleGainRamp(0.0),
        ConsoleGainRamp(initialCrossfade.toDouble()),
    )
    private val limiter = MaestroBusLimiter()
    private var drainStarted = false
    private var paddingFrames = 0

    var nextOutputFrame: Long = 0
        private set

    var emittedFrames: Long = 0
        private set

    /**
     * Queues [frameCount] frames on the output timeline and returns how many frames were emitted
     * into [output] starting at [outputOffsetFrames]. The limiter retains up to [LOOKAHEAD_FRAMES]
     * frames without emitting leading silence. Input, output and automation use the same frame
     * numbers; the return count, not the input count, advances the AudioTrack write cursor.
     *
     * The crossfader is constant-power at correlation 0 (independent sources), and equal-sum
     * at correlation 1 (identical in-phase sources). Correlation is explicit, not block-estimated.
     */
    fun render(
        deckA: FloatArray,
        deckB: FloatArray,
        frameCount: Int,
        output: FloatArray,
        outputOffsetFrames: Int = 0,
        automation: ConsoleAutomationSource? = null,
    ): Int {
        require(!drainStarted && frameCount in 0..minOf(deckA.size, deckB.size) / 2)
        val expected = frameCount - minOf(frameCount.toLong(), (LOOKAHEAD_FRAMES - nextOutputFrame).coerceAtLeast(0L)).toInt()
        require(outputOffsetFrames in 0..output.size / 2 - expected)
        var event = automation?.peek()
        var outputIndex = outputOffsetFrames * 2
        for (inputFrame in 0 until frameCount) {
            val frame = nextOutputFrame++
            while (event != null && event.outputFrame <= frame) {
                check(event.outputFrame == frame) { "Automation missed output frame ${event.outputFrame}" }
                ramps[event.lane.ordinal].apply(event)
                val source = checkNotNull(automation)
                source.removeFirst()
                event = source.peek()
            }
            val fade = ramps[4].valueAt(frame)
            val weightA = if (fade == 1.0) 0.0 else cos(fade * (PI * 0.5))
            val weightB = if (fade == 0.0) 0.0 else sin(fade * (PI * 0.5))
            val scale = if (crossfadeCorrelation == 0f) 1.0 else
                sqrt(1.0 + 2.0 * crossfadeCorrelation * weightA * weightB)
            val gainA = weightA * ramps[0].valueAt(frame) * dbToLinear(ramps[1].valueAt(frame)) / scale
            val gainB = weightB * ramps[2].valueAt(frame) * dbToLinear(ramps[3].valueAt(frame)) / scale
            val sample = inputFrame * 2
            if (limiter.push(
                    finite(deckA[sample]) * gainA + finite(deckB[sample]) * gainB,
                    finite(deckA[sample + 1]) * gainA + finite(deckB[sample + 1]) * gainB,
                    output, outputIndex,
                )
            ) outputIndex += 2
        }
        emittedFrames += expected
        return expected
    }

    /** Finishes a finite render with exactly one emitted frame per input frame. Not an idle operation. */
    fun drain(output: FloatArray, offsetFrames: Int = 0): Int {
        require(offsetFrames in 0..output.size / 2)
        drainStarted = true
        val count = minOf(nextOutputFrame - emittedFrames, (output.size / 2 - offsetFrames).toLong()).toInt()
        if (count == 0) return 0
        while (paddingFrames + nextOutputFrame < LOOKAHEAD_FRAMES) {
            limiter.push(0.0, 0.0, output, offsetFrames * 2)
            paddingFrames++
        }
        for (frame in offsetFrames until offsetFrames + count) limiter.push(0.0, 0.0, output, frame * 2)
        emittedFrames += count
        return count
    }

    private fun finite(value: Float): Double = if (value.isFinite()) value.toDouble() else 0.0
    private fun dbToLinear(db: Double): Double = if (db == 0.0) 1.0 else 10.0.pow(db / 20.0)

    companion object {
        const val SAMPLE_RATE = 48_000
        const val LOOKAHEAD_FRAMES = 144
        const val CEILING = 0.89125f
    }
}
